package com.dtp.orderservice.service;

import com.dtp.orderservice.exception.PlacementException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;

@Service
public class MatchBook {
    private static final Logger log = LoggerFactory.getLogger(MatchBook.class);
    public record Pair(long buy, long sell) {}
    public record Claim(UUID executionId, long buy, long sell, long instrumentId,
                        BigDecimal quantity, BigDecimal price) {}

    private record Terms(UUID cash, UUID shares, long instrument, BigDecimal quantity, BigDecimal price) {}

    // Rank compatible pairs, so an incompatible best bid cannot starve a smaller order.
    private static final String ELIGIBLE = """
            select b.id bid,s.id ask,b.instrument_id,least(b.remaining,s.remaining) quantity,b.reference cash,s.reference shares,
                   case when (b.created_at,b.id)<(s.created_at,s.id) then b.price else s.price end price
            from eligible_limits b join eligible_limits s on b.instrument_id=s.instrument_id
                and b.price>=s.price
                and b.owner_id<>s.owner_id and b.account_id<>s.account_id
            join held_cash w on w.reference=b.reference and w.owner_id=b.owner_id
                and w.account_id=b.account_id and w.amount=b.reserved_amount and w.amount=b.quantity*b.price
            join held_inventory h on h.reference=s.reference and h.owner_id=s.owner_id
                and h.account_id=s.account_id and h.instrument_id=s.instrument_id and h.quantity=s.quantity
            where b.order_side='BUY' and s.order_side='SELL' and s.reserved_amount is null
                and (? or b.remaining=s.remaining)
                and b.price*least(b.remaining,s.remaining)=trunc(b.price*least(b.remaining,s.remaining),4)
                and ((b.created_at,b.id)<(s.created_at,s.id)
                    or s.price*least(b.remaining,s.remaining)=trunc(s.price*least(b.remaining,s.remaining),4))
            """;
    private static final String BEST = ELIGIBLE + """
            order by b.price desc,b.created_at,b.id,s.price,s.created_at,s.id limit 1
            """;
    private static final RowMapper<Claim> CLAIM = (rs, n) -> new Claim(
            rs.getObject("execution_id", UUID.class), rs.getLong("buy_order_id"), rs.getLong("sell_order_id"),
            rs.getLong("instrument_id"), rs.getBigDecimal("quantity"), rs.getBigDecimal("price"));
    private final JdbcTemplate db;

    private final boolean partial;

    public MatchBook(JdbcTemplate db, @org.springframework.beans.factory.annotation.Value("${matching.partial-enabled:false}") boolean partial) {
        this.partial = partial;
        this.db = db;
    }

    public Optional<Pair> next() {
        var candidate = db.query(BEST, (rs, n) -> new Pair(rs.getLong("bid"), rs.getLong("ask")), partial).stream().findFirst();
        candidate.ifPresent(pair -> log.debug("event=candidate buy={} sell={}", pair.buy(), pair.sell()));
        return candidate;
    }

    @Transactional
    public Claim claim(long buy, long sell) {
        lockOrders(buy, sell);
        var existing = db.query("select * from match_claims where buy_order_id=? and sell_order_id=?",
                CLAIM, buy, sell);
        if (!existing.isEmpty()) {
            return existing.getFirst();
        }
        // Take the reservation lock before the account share lock inside eligible_limits.
        // Otherwise a capture of an earlier allocation can hold cash while waiting for the account.
        db.queryForList("""
                select w.reference from held_cash w join order_placements p using(reference)
                where p.order_id=? for share of w
                """, UUID.class, buy);
        // Rank without locks. A stale caller already holds its own pair and must never
        // acquire a third order out of sequence while competing for the shared side.
        String requested = ELIGIBLE + " and b.id=? and s.id=? and (b.id,s.id)=(select bid,ask from ("
                + BEST + ") ranked) for share of b,s,w,h";
        var terms = db.query(requested, (r, n) -> new Terms(
                r.getObject("cash", UUID.class),
                r.getObject("shares", UUID.class), r.getLong("instrument_id"),
                r.getBigDecimal("quantity"), r.getBigDecimal("price")), partial, buy, sell, partial)
                .stream().findFirst()
                .orElseThrow(MatchBook::conflict);
        var claim = db.queryForObject("""
                insert into match_claims(execution_id,buy_order_id,sell_order_id,buy_reference,sell_reference,
                    instrument_id,quantity,price,retry_at)
                values(gen_random_uuid(),?,?,?,?,?,?,?,now()+interval '10 seconds') returning *
                """, CLAIM, buy, sell, terms.cash(), terms.shares(), terms.instrument(),
                terms.quantity(), terms.price());
        if (db.update("""
                update orders set status='MATCHING',version=version+1,updated_at=now()
                where id in (?,?) and status in ('PENDING','PARTIALLY_FILLED','MATCHED_PENDING_SETTLEMENT')
                """, buy, sell) != 2) throw conflict();
        log.info("event=pair_claimed buy={} sell={}", buy, sell);
        return claim;
    }

    private void lockOrders(long buy, long sell) {
        if (db.queryForList("select id from orders where id in (?,?) order by id for update",
                Long.class, buy, sell).size() != 2) throw conflict();
    }

    public Claim read(UUID id) {
        return db.query("select * from match_claims where execution_id=?", CLAIM, id).stream().findFirst()
                .orElseThrow(() -> new PlacementException(HttpStatus.NOT_FOUND, "Claim not found."));
    }

    // Lease only delivery, never eligibility. A timeout cannot reopen either order.
    @Transactional
    public Optional<Claim> recover() {
        return db.query("""
                update match_claims set attempts=attempts+1,
                    retry_at=now()+make_interval(secs=>least(600,10*(1 << attempts)))
                where execution_id=(select execution_id from match_claims
                    where confirmed_at is null and attempts<8 and retry_at<=now()
                    order by retry_at,execution_id limit 1 for update skip locked)
                returning *
                """, (rs, n) -> {
            var claim = CLAIM.mapRow(rs, n);
            log.info("event=recovery_retry buy={} sell={} attempt={}",
                    claim.buy(), claim.sell(), rs.getInt("attempts"));
            return claim;
        }).stream().findFirst();
    }

    @Transactional
    public void confirm(UUID id) {
        var claim = read(id);
        lockOrders(claim.buy(), claim.sell());
        if (db.queryForObject("select exists(select from settlement_progress where execution_id=?)", Boolean.class, id)) return;
        // The composite FK binds evidence to both orders, instrument, quantity and price.
        var confirmed = db.queryForList("""
                select c.confirmed_at is not null from match_claims c
                join execution_evidence e using(execution_id)
                join orders b on b.id=c.buy_order_id and b.order_side='BUY'
                join orders s on s.id=c.sell_order_id and s.order_side='SELL'
                join order_placements pb on pb.reference=c.buy_reference and pb.order_id=b.id
                join order_placements ps on ps.reference=c.sell_reference and ps.order_id=s.id
                join held_cash w on w.reference=pb.reference and w.amount=b.reserved_amount
                    and w.owner_id=b.owner_id and w.account_id=b.account_id
                join held_inventory h on h.reference=ps.reference and h.quantity=s.quantity
                    and h.owner_id=s.owner_id and h.account_id=s.account_id and h.instrument_id=c.instrument_id
                where c.execution_id=? and e.total_amount=c.quantity*c.price
                    and b.owner_id<>s.owner_id and b.account_id<>s.account_id
                    and b.order_type='LIMIT' and s.order_type='LIMIT' and s.reserved_amount is null
                    and b.claimed_quantity>=c.quantity and s.claimed_quantity>=c.quantity and b.price*b.quantity=w.amount
                    and b.instrument_id=c.instrument_id and s.instrument_id=c.instrument_id
                    and (pb.owner_id,pb.account_id,pb.instrument_id,pb.quantity,pb.price,pb.order_side)
                        =(b.owner_id,b.account_id,b.instrument_id,b.quantity,b.price,b.order_side)
                    and (ps.owner_id,ps.account_id,ps.instrument_id,ps.quantity,ps.price,ps.order_side)
                        =(s.owner_id,s.account_id,s.instrument_id,s.quantity,s.price,s.order_side)
                    and c.price between s.price and b.price
                    and c.price=case when (b.created_at,b.id)<(s.created_at,s.id) then b.price else s.price end
                for share of e,pb,ps,w,h
                """, Boolean.class, id);
        if (confirmed.isEmpty()) {
            log.warn("event=inconsistent_execution_or_reservation buy={} sell={}", claim.buy(), claim.sell());
            throw conflict();
        }
        if (!confirmed.getFirst()) {
            if (db.update("""
                    update orders set version=version+1,updated_at=now(),
                        status=case when status='MATCHING' then 'MATCHED_PENDING_SETTLEMENT' else status end
                    where id in (?,?) and status in ('MATCHING','CANCELLING','CANCEL_PENDING_SETTLEMENT')
                    """, claim.buy(), claim.sell()) != 2) throw conflict();
            db.update("update match_claims set confirmed_at=now(),retry_at=null where execution_id=?", id);
        }
    }

    // Read-only aggregate diagnostics. Do not emit order payloads, UUIDs or tokens.
    @Scheduled(fixedDelay = 60000, initialDelay = 60000)
    public void monitor() {
        var stats = db.queryForMap("""
                select (select coalesce(extract(epoch from (now() at time zone 'UTC'-min(created_at))),0)
                        from orders where status='PENDING') as oldest_seconds,
                    count(*) filter(where e.id is null) as awaiting_trade,
                    count(*) filter(where e.id is not null and c.confirmed_at is null) as awaiting_confirmation,
                    count(*) filter(where e.settlement_status='PENDING') as unsettled,
                    count(*) filter(where c.confirmed_at is null and c.attempts=8 and c.retry_at<=now()) as paused,
                    (select deadlocks from pg_stat_database where datname=current_database()) as deadlocks
                from match_claims c left join execution_evidence e using(execution_id)
                """);
        log.info("event=matching_health {}", stats);
        if (((Number) stats.get("paused")).longValue() > 0) {
            log.error("event=reconciliation_paused count={}", stats.get("paused"));
        }
    }

    private static PlacementException conflict() {
        return new PlacementException(HttpStatus.CONFLICT, "Execution preconditions not met.");
    }
}
