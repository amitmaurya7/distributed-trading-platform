package com.dtp.portfolioservice.service;

import com.dtp.portfolioservice.repository.HoldingRepository;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.UUID;

@Service
public class ShareReservations {
    public enum Action { RESERVE, CHECK, RESOLVE, RELEASE }
    public enum State { UNKNOWN, NOT_FOUND, REJECTED, HELD, CONSUMED, RELEASED }
    public enum Eligibility { ELIGIBLE, NOT_FOUND, REJECTED }
    public record Command(@Positive long ownerId, @Positive long accountId, @Positive long instrumentId,
                          @NotNull @Positive @Digits(integer = 15, fraction = 4) BigDecimal quantity) {}
    public record Receipt(UUID reference, Command command, State state) {}
    public record Cancellation(@Positive long orderId, @Valid @NotNull Command command) {}
    public record ReleaseProof(UUID reference, long cancelledOrderId, Command command, State state) {}
    public static class ReferenceConflict extends RuntimeException {}

    private final JdbcTemplate db;
    private final HoldingRepository holdings;

    public ShareReservations(JdbcTemplate db, HoldingRepository holdings) {
        this.db = db;
        this.holdings = holdings;
    }

    // Serialize by reference before locking inventory. RESOLVE and RELEASE fence missing requests.
    @Transactional
    public Receipt apply(UUID reference, Action action, Command command, Eligibility eligibility) {
        boolean created = action != Action.CHECK && db.update("""
                insert into share_reservations(reference,owner_id,account_id,instrument_id,quantity,state)
                values (?,?,?,?,?,'RELEASED') on conflict(reference) do nothing
                """, reference, command.ownerId(), command.accountId(), command.instrumentId(), command.quantity()) == 1;
        State state = db.query("select * from share_reservations where reference=? for update", (rs, row) -> {
            if (rs.getLong("owner_id") != command.ownerId() || rs.getLong("account_id") != command.accountId()
                    || rs.getLong("instrument_id") != command.instrumentId()
                    || rs.getBigDecimal("quantity").compareTo(command.quantity()) != 0) {
                throw new ReferenceConflict();
            }
            return State.valueOf(rs.getString("state"));
        }, reference).stream().findFirst().orElse(State.UNKNOWN);

        if (created && action == Action.RESERVE) {
            state = switch (eligibility) {
                case NOT_FOUND -> State.NOT_FOUND;
                case REJECTED -> State.REJECTED;
                case ELIGIBLE -> holdings.findByAccountIdAndInstrumentId(command.accountId(), command.instrumentId())
                        .map(h -> h.reserve(command.quantity()) ? State.HELD : State.REJECTED)
                        .orElse(State.NOT_FOUND);
            };
        } else if (action == Action.RELEASE && state == State.HELD) {
            holdings.findByAccountIdAndInstrumentId(command.accountId(), command.instrumentId())
                    .orElseThrow().release(command.quantity());
            state = State.RELEASED;
        } else {
            return new Receipt(reference, command, state);
        }
        db.update("update share_reservations set state=?, updated_at=now() where reference=?", state.name(), reference);
        return new Receipt(reference, command, state);
    }

    // Unlike placement compensation, never insert a fence or treat a generic RELEASED as proof.
    @Transactional
    public ReleaseProof cancel(UUID reference, Cancellation cancellation) {
        Command command = cancellation.command();
        long orderId = cancellation.orderId();
        if (db.queryForObject("""
                select exists(select from residual_authority where reference=? and order_id=? and order_side='SELL'
                    and owner_id=? and account_id=? and instrument_id=? and residual=?)
                """, Boolean.class, reference, orderId, command.ownerId(), command.accountId(),
                command.instrumentId(), command.quantity())) {
            return cancelResidual(reference, orderId, command);
        }
        State state = db.query("""
                select state from share_reservations
                where reference=? and owner_id=? and account_id=? and instrument_id=? and quantity=?
                  and (state='HELD' or (state='RELEASED' and cancelled_order_id=?))
                for update
                """, (rs, row) -> State.valueOf(rs.getString(1)), reference, command.ownerId(),
                command.accountId(), command.instrumentId(), command.quantity(), orderId)
                .stream().findFirst().orElseThrow(ReferenceConflict::new);
        if (state == State.HELD) {
            var holding = holdings.findByAccountIdAndInstrumentId(command.accountId(), command.instrumentId())
                    .orElseThrow(ReferenceConflict::new);
            // Under the holding lock the committed HELD sum must reconcile with blocked inventory.
            BigDecimal held = db.queryForObject("""
                    select sum(outstanding) from inventory_backing
                    where account_id=? and instrument_id=? and state='HELD'
                    """, BigDecimal.class, command.accountId(), command.instrumentId());
            if (holding.getBlockedQuantity().compareTo(held) != 0) {
                throw new ReferenceConflict();
            }
            holding.release(command.quantity());
            db.update("""
                    update share_reservations set state='RELEASED',cancelled_order_id=?,updated_at=now()
                    where reference=?
                    """, orderId, reference);
        }
        return new ReleaseProof(reference, orderId, command, State.RELEASED);
    }

    private ReleaseProof cancelResidual(UUID ref, long orderId, Command cmd) {
        db.query("""
                select reference from share_reservations where reference=? and owner_id=? and account_id=?
                    and instrument_id=? and state in ('HELD','CONSUMED') for update
                """, (r,n) -> r.getObject(1), ref, cmd.ownerId(), cmd.accountId(), cmd.instrumentId())
                .stream().findFirst().orElseThrow(ReferenceConflict::new);
        if (!db.queryForObject("select exists(select from residual_releases where reference=?)", Boolean.class, ref)) {
            var holding = holdings.findByAccountIdAndInstrumentId(cmd.accountId(), cmd.instrumentId())
                    .orElseThrow(ReferenceConflict::new);
            boolean backed = db.queryForObject("""
                    select exists(select from inventory_backing where reference=? and state='HELD' and outstanding>=?
                        and (select sum(outstanding) from inventory_backing
                             where account_id=? and instrument_id=? and state='HELD')=?)
                    """, Boolean.class, ref, cmd.quantity(), cmd.accountId(), cmd.instrumentId(), holding.getBlockedQuantity());
            if (!backed) throw new ReferenceConflict();
            holding.release(cmd.quantity());
            db.update("insert into residual_releases(reference,order_id,units) values(?,?,?)", ref, orderId, cmd.quantity());
            db.update("""
                    update share_reservations set state='CONSUMED',updated_at=now()
                    where reference=? and exists(select from inventory_backing where reference=? and outstanding=0)
                    """, ref, ref);
        }
        return new ReleaseProof(ref, orderId, cmd, State.RELEASED);
    }
}
