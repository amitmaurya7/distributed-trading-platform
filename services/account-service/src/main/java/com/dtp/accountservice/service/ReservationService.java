package com.dtp.accountservice.service;

import com.dtp.accountservice.entity.Account;
import com.dtp.accountservice.entity.WalletTransaction;
import com.dtp.accountservice.enums.AccountStatus;
import com.dtp.accountservice.enums.AccountType;
import com.dtp.accountservice.enums.TransactionType;
import com.dtp.accountservice.exception.WalletConflictException;
import com.dtp.accountservice.repository.AccountRepository;
import com.dtp.accountservice.repository.WalletTransactionRepository;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.UUID;

@Service
public class ReservationService {
    public enum Action { RESERVE, CHECK, RESOLVE, RELEASE }
    public enum State { HELD, CONSUMED, NOT_FOUND, REJECTED, RELEASED, UNKNOWN }
    public record Command(@Positive long ownerId, @Positive long accountId,
                          @NotNull @Positive @Digits(integer = 15, fraction = 4) BigDecimal amount) {}
    public record Receipt(UUID reference, State state) {}

    private final JdbcTemplate jdbc;
    private final AccountRepository accounts;
    private final WalletTransactionRepository ledger;

    public ReservationService(JdbcTemplate jdbc, AccountRepository accounts, WalletTransactionRepository ledger) {
        this.jdbc = jdbc;
        this.accounts = accounts;
        this.ledger = ledger;
    }

    @Transactional
    public Receipt apply(UUID reference, Action action, Command command) {
        // Serialize by reference first, then by account. A missing RESOLVE or RELEASE
        // installs a permanent fence against an in-flight, late RESERVE.
        boolean inserted = action != Action.CHECK && jdbc.update("""
                insert into wallet_reservations(reference,owner_id,account_id,amount,state)
                values (?,?,?,?,'RELEASED') on conflict (reference) do nothing
                """, reference, command.ownerId(), command.accountId(), command.amount()) == 1;
        var states = jdbc.query("""
                select * from wallet_reservations where reference=? for update
                """, (rs, row) -> {
            if (rs.getLong("owner_id") != command.ownerId() || rs.getLong("account_id") != command.accountId()
                    || rs.getBigDecimal("amount").compareTo(command.amount()) != 0) {
                throw new WalletConflictException("Reservation reference mismatch.");
            }
            return State.valueOf(rs.getString("state"));
        }, reference);
        if (states.isEmpty()) {
            return new Receipt(reference, State.UNKNOWN);
        }
        State state = states.getFirst();
        if (inserted && action == Action.RESERVE) {
            state = reserve(reference, command);
        } else if (action == Action.RELEASE && state == State.HELD) {
            Account account = accounts.findForUpdateByIdAndUserId(command.accountId(), command.ownerId())
                    .orElseThrow();
            if (account.getBlockedBalance().compareTo(command.amount()) < 0
                    || account.getAvailableBalance().add(command.amount()).setScale(4).precision() > 19) {
                throw new WalletConflictException("Unsafe release balance.");
            }
            move(account, reference, command.amount(), TransactionType.ORDER_RELEASE);
            state = State.RELEASED;
        } else {
            return new Receipt(reference, state);
        }
        jdbc.update("update wallet_reservations set state=? where reference=?", state.name(), reference);
        return new Receipt(reference, state);
    }

    public record Refund(UUID reference, State state, BigDecimal releasedAmount) {}

    // A placement compensation fence is also RELEASED, but has no financial effect.
    @Transactional
    public Refund releaseAccepted(UUID reference, Command command) {
        var residual = jdbc.queryForList("""
                select a.order_id from residual_authority a where a.reference=? and a.order_side='BUY'
                    and a.owner_id=? and a.account_id=? and a.refund=?
                """, Long.class, reference, command.ownerId(), command.accountId(), command.amount());
        if (!residual.isEmpty()) return releaseResidual(reference, command, residual.getFirst());
        State state = apply(reference, Action.CHECK, command).state();
        if (state != State.HELD && state != State.RELEASED) {
            throw new WalletConflictException("No accepted reservation.");
        }
        requireEntry(reference, command, TransactionType.ORDER_BLOCK);
        apply(reference, Action.RELEASE, command);
        requireEntry(reference, command, TransactionType.ORDER_RELEASE);
        return new Refund(reference, State.RELEASED, command.amount());
    }

    private Refund releaseResidual(UUID ref, Command cmd, long orderId) {
        var original = jdbc.query("""
                select amount from wallet_reservations where reference=? and owner_id=? and account_id=?
                    and state in ('HELD','CONSUMED') for update
                """, (r,n) -> r.getBigDecimal(1), ref, cmd.ownerId(), cmd.accountId()).stream()
                .findFirst().orElseThrow(() -> new WalletConflictException("Missing reservation."));
        requireEntry(ref, new Command(cmd.ownerId(), cmd.accountId(), original), TransactionType.ORDER_BLOCK);
        if (!jdbc.queryForObject("select exists(select from residual_releases where reference=?)", Boolean.class, ref)) {
            var account = accounts.findForUpdateByIdAndUserId(cmd.accountId(), cmd.ownerId()).orElseThrow();
            boolean backed = jdbc.queryForObject("""
                    select exists(select from cash_backing where reference=? and state='HELD' and outstanding>=?
                        and (select sum(outstanding) from cash_backing where account_id=? and state='HELD')=?)
                    """, Boolean.class, ref, cmd.amount(), cmd.accountId(), account.getBlockedBalance());
            if (!backed) throw new WalletConflictException("Residual cash mismatch.");
            move(account, ref, cmd.amount(), TransactionType.ORDER_RELEASE);
            jdbc.update("insert into residual_releases(reference,order_id,units) values(?,?,?)", ref, orderId, cmd.amount());
            jdbc.update("""
                    update wallet_reservations set state='CONSUMED'
                    where reference=? and exists(select from cash_backing where reference=? and outstanding=0)
                    """, ref, ref);
        }
        requireEntry(ref, cmd, TransactionType.ORDER_RELEASE);
        return new Refund(ref, State.RELEASED, cmd.amount());
    }

    private void requireEntry(UUID reference, Command command, TransactionType type) {
        if (!jdbc.queryForObject("""
                select exists(select 1 from wallet_transactions where account_id=? and transaction_type=?
                    and reference_id=? and amount=? and balance_after is not null and status='COMPLETED')
                """, Boolean.class, command.accountId(), type.name(), reference.toString(), command.amount())) {
            throw new WalletConflictException("Reservation ledger mismatch.");
        }
    }

    private State reserve(UUID reference, Command command) {
        var owned = accounts.findForUpdateByIdAndUserId(command.accountId(), command.ownerId());
        if (owned.isEmpty()) {
            return State.NOT_FOUND;
        }
        Account account = owned.get();
        if (account.getStatus() != AccountStatus.ACTIVE || account.getAccountType() != AccountType.CASH
                || account.getAvailableBalance().compareTo(command.amount()) < 0
                || account.getBlockedBalance().add(command.amount()).setScale(4).precision() > 19) {
            return State.REJECTED;
        }
        move(account, reference, command.amount(), TransactionType.ORDER_BLOCK);
        return State.HELD;
    }

    private void move(Account account, UUID reference, BigDecimal amount, TransactionType type) {
        BigDecimal delta = type == TransactionType.ORDER_BLOCK ? amount : amount.negate();
        account.setAvailableBalance(account.getAvailableBalance().subtract(delta));
        account.setBlockedBalance(account.getBlockedBalance().add(delta));
        var entry = new WalletTransaction(account, type, amount, reference.toString(), null);
        entry.completeWithBalance();
        ledger.saveAndFlush(entry);
    }
}
