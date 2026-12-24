package com.dtp.orderservice.service;

import com.dtp.orderservice.exception.PlacementException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class CancellationStore {
    public record Target(long id, long owner) {}
    static final class InconsistentIntent extends RuntimeException {}
    public sealed interface Instruction permits Release, ShareRelease {}
    public record Release(UUID reference, long ownerId, long accountId, BigDecimal amount) implements Instruction {}
    public record ShareRelease(UUID reference, long orderId, long ownerId, long accountId,
                               long instrumentId, BigDecimal quantity) implements Instruction {}

    private final JdbcTemplate db;
    private final int retry;
    private final int batch;

    public CancellationStore(JdbcTemplate db, @Value("${placement.retry-seconds}") int retry,
                             @Value("${placement.batch-size}") int batch) {
        this.db = db;
        this.retry = Math.clamp(retry, 1, 3600);
        this.batch = Math.clamp(batch, 1, 100);
    }

    @Transactional
    public Optional<Instruction> begin(Target target) {
        String status = db.query("select status from orders where id=? and owner_id=? for update",
                (rs, n) -> rs.getString(1), target.id(), target.owner()).stream().findFirst()
                .orElseThrow(() -> new PlacementException(HttpStatus.NOT_FOUND, "Order not found."));
        if ("CANCELLED".equals(status)) {
            return Optional.empty();
        }
        Instruction release = db.<Instruction>query("""
                select p.reference, o.account_id, o.reserved_amount, o.order_side, o.instrument_id, o.quantity
                from orders o
                join order_placements p on p.order_id=o.id and p.state='ACCEPTED' and p.order_side=o.order_side
                    and p.owner_id=o.owner_id and p.account_id=o.account_id and p.instrument_id=o.instrument_id
                    and p.quantity=o.quantity and p.price=o.price
                    and ((o.order_side='BUY' and p.quantity*p.price=o.reserved_amount)
                      or (o.order_side='SELL' and o.reserved_amount is null))
                where o.id=? and o.status in ('PENDING','CANCELLING')
                    and o.order_type='LIMIT' and o.filled_quantity=0
                """, (rs, n) -> {
                    UUID reference = rs.getObject("reference", UUID.class);
                    long account = rs.getLong("account_id");
                    return "SELL".equals(rs.getString("order_side"))
                            ? new ShareRelease(reference, target.id(), target.owner(), account,
                                    rs.getLong("instrument_id"), rs.getBigDecimal("quantity"))
                            : new Release(reference, target.owner(), account, rs.getBigDecimal("reserved_amount"));
                }, target.id()).stream().findFirst()
                .orElseThrow(() -> {
                    if ("CANCELLING".equals(status)) {
                        return new InconsistentIntent();
                    }
                    return new PlacementException(HttpStatus.CONFLICT, "Only eligible unfilled LIMIT orders can be cancelled.");
                });
        if ("PENDING".equals(status)) {
            db.update("""
                    update orders set status='CANCELLING', version=version+1, updated_at=now(),
                        cancel_retry_at=now()+make_interval(secs => ?) where id=?
                    """, retry, target.id());
        }
        return Optional.of(release);
    }

    @Transactional
    public List<Target> claimDue() {
        return db.query("""
                with due as (
                    select id from orders where status='CANCELLING' and cancel_retry_at<=now()
                    order by cancel_retry_at,id limit ? for update skip locked
                )
                update orders o set cancel_retry_at=now()+make_interval(secs =>
                    least(3600, ? * (1 << least(cancel_attempts, 10)))),
                    cancel_attempts=least(cancel_attempts+1, 11)
                from due where o.id=due.id returning o.id,o.owner_id
                """, (rs, n) -> new Target(rs.getLong(1), rs.getLong(2)), batch, retry);
    }

    @Transactional
    public void finish(Target target) {
        db.update("""
                update orders set status='CANCELLED', version=version+1, updated_at=now(), cancel_retry_at=null
                where id=? and owner_id=? and status='CANCELLING' and filled_quantity=0
                """, target.id(), target.owner());
    }

    @Transactional
    public void pause(Target target) {
        db.update("update orders set cancel_retry_at=null where id=? and owner_id=? and status='CANCELLING'",
                target.id(), target.owner());
    }
}
