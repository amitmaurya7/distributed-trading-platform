package com.dtp.orderservice.service;

import com.dtp.orderservice.dto.request.PlaceOrderRequest;
import com.dtp.orderservice.entity.Order;
import com.dtp.orderservice.repository.OrderRepository;
import com.dtp.orderservice.service.Placement.State;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class PlacementStore {
    private static final RowMapper<Placement> ROW = (rs, n) -> new Placement(
            rs.getObject("reference", UUID.class), rs.getLong("owner_id"),
            new PlaceOrderRequest(rs.getLong("account_id"), rs.getLong("instrument_id"), "LIMIT", rs.getString("order_side"),
                    rs.getBigDecimal("quantity"), rs.getBigDecimal("price")),
            State.valueOf(rs.getString("state")), rs.getObject("order_id", Long.class));

    private final JdbcTemplate db;
    private final OrderRepository orders;
    private final int retry;
    private final int abandon;
    private final int batch;

    public PlacementStore(JdbcTemplate db, OrderRepository orders, @Value("${placement.retry-seconds}") int retry,
                          @Value("${placement.abandon-seconds}") int abandon, @Value("${placement.batch-size}") int batch) {
        this.db = db;
        this.orders = orders;
        this.retry = Math.max(1, retry);
        this.abandon = Math.max(this.retry, abandon);
        this.batch = Math.clamp(batch, 1, 100);
    }

    public Optional<Placement> find(long owner, String key) {
        return db.query("select * from order_placements where owner_id=? and request_key=?", ROW, owner, key)
                .stream().findFirst();
    }

    @Transactional
    public Placement begin(UUID ref, long owner, String key, PlaceOrderRequest request) {
        db.update("""
                insert into order_placements(reference,owner_id,request_key,account_id,instrument_id,quantity,price,order_side,retry_at)
                values (?,?,?,?,?,?,?,?, now()+make_interval(secs => ?)) on conflict(owner_id,request_key) do nothing
                """, ref, owner, key, request.accountId(), request.instrumentId(), request.quantity(), request.price(), request.orderSide(), retry);
        return find(owner, key).orElseThrow();
    }

    // Never keep a placement row locked during HTTP. An expiry decision and an acceptance
    // compete for this same row, so a stale HELD response cannot undo compensation.
    @Transactional
    public Placement finish(UUID ref, State decision) {
        Placement p = db.queryForObject("select * from order_placements where reference=? for update", ROW, ref);
        if (p.state() != State.RESERVING && !(p.state() == State.RELEASING && decision == State.RELEASED)) {
            return p;
        }
        Long orderId = null;
        if (decision == State.ACCEPTED) {
            var r = p.request();
            var order = r.sell()
                    ? Order.acceptedSell(p.owner(), r.accountId(), r.instrumentId(), r.quantity(), r.price())
                    : Order.acceptedBuy(p.owner(), r.accountId(), r.instrumentId(), r.quantity(), r.price(), r.reserve());
            orderId = orders.saveAndFlush(order).getId();
        }
        db.update("update order_placements set state=?,order_id=? where reference=?", decision.name(), orderId, ref);
        return new Placement(ref, p.owner(), p.request(), decision, orderId);
    }

    @Transactional
    public List<Placement> claimDue() {
        return db.query("""
                with due as (
                    select reference from order_placements where state in ('RESERVING','RELEASING')
                    and retry_at <= now() order by retry_at,reference limit ? for update skip locked
                )
                update order_placements p set retry_at=now()+make_interval(secs => ?),
                    state=case when p.created_at <= now()-make_interval(secs => ?) then 'RELEASING' else state end
                from due where p.reference=due.reference returning p.*
                """, ROW, batch, retry, abandon);
    }
}
