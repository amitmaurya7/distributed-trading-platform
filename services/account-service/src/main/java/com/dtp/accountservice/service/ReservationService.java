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
    public enum State { HELD, NOT_FOUND, REJECTED, RELEASED, UNKNOWN }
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
            move(account, reference, command.amount(), TransactionType.ORDER_RELEASE);
            state = State.RELEASED;
        } else {
            return new Receipt(reference, state);
        }
        jdbc.update("update wallet_reservations set state=? where reference=?", state.name(), reference);
        return new Receipt(reference, state);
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
