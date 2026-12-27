package com.dtp.accountservice.service;

import com.dtp.accountservice.dto.response.WalletTransactionResponse;
import com.dtp.accountservice.entity.Account;
import com.dtp.accountservice.entity.WalletTransaction;
import com.dtp.accountservice.enums.AccountStatus;
import com.dtp.accountservice.enums.AccountType;
import com.dtp.accountservice.enums.TransactionType;
import com.dtp.accountservice.exception.AccountNotFoundException;
import com.dtp.accountservice.exception.WalletConflictException;
import com.dtp.accountservice.repository.AccountRepository;
import com.dtp.accountservice.repository.WalletTransactionRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;

@Service
public class WalletService {
    private final AccountRepository accounts;
    private final WalletTransactionRepository transactions;

    public WalletService(AccountRepository accounts, WalletTransactionRepository transactions) {
        this.accounts = accounts;
        this.transactions = transactions;
    }

    public record Outcome(WalletTransactionResponse transaction, boolean replay) {}

    @Transactional
    public Outcome apply(long ownerId, long accountId, TransactionType type, String key, BigDecimal amount) {
        if (amount.signum() <= 0 || amount.scale() > 4 || amount.scale() < 0 || amount.precision() - amount.scale() > 15) {
            throw new IllegalArgumentException("Invalid wallet amount");
        }
        amount = amount.setScale(4);

        // Serialize the replay lookup and balance decision on the same owner-scoped row.
        Account account = accounts.findForUpdateByIdAndUserId(accountId, ownerId)
                .orElseThrow(AccountNotFoundException::new);
        requireActiveCash(account);
        var prior = transactions.findOutcome(accountId, type, key);
        if (prior.isPresent()) {
            WalletTransaction original = prior.get();
            if (original.getAmount().compareTo(amount) != 0) {
                throw new WalletConflictException("Idempotency key already used with a different amount.");
            }
            return new Outcome(WalletTransactionResponse.from(original), true);
        }

        BigDecimal balance = account.getAvailableBalance();
        BigDecimal result = switch (type) {
            case DEPOSIT -> balance.add(amount);
            case WITHDRAWAL -> balance.subtract(amount);
            default -> throw new IllegalArgumentException("Unsupported wallet operation");
        };
        if (result.signum() < 0) {
            throw new WalletConflictException("Insufficient available balance.");
        }
        if (result.precision() > 19) {
            throw new WalletConflictException("Available balance limit exceeded.");
        }
        var incoming = account.getIncomingSettlement();
        if (incoming.signum() > 0 && result.add(account.getBlockedBalance()).add(incoming).setScale(4).precision() > 19) {
            throw new WalletConflictException("Balance would prevent settlement.");
        }
        // Keep room for compensation when a deposit approaches the NUMERIC ceiling.
        if (type == TransactionType.DEPOSIT && result.add(account.getBlockedBalance()).precision() > 19
                && result.add(transactions.heldForOrders(accountId)).precision() > 19) {
            throw new WalletConflictException("Balance would prevent returning reserved funds.");
        }
        account.setAvailableBalance(result);
        var entry = new WalletTransaction(account, type, amount, key, null);
        entry.completeWithBalance();
        return new Outcome(WalletTransactionResponse.from(transactions.saveAndFlush(entry)), false);
    }

    @Transactional(readOnly = true)
    public List<WalletTransactionResponse> history(long ownerId, long accountId, int page, int size) {
        requireActiveCash(accounts.findByIdAndUserId(accountId, ownerId)
                .orElseThrow(AccountNotFoundException::new));
        return transactions.findByAccountIdOrderByCreatedAtDescIdDesc(accountId, PageRequest.of(page, size))
                .stream().map(WalletTransactionResponse::from).toList();
    }

    private static void requireActiveCash(Account account) {
        if (account.getStatus() != AccountStatus.ACTIVE || account.getAccountType() != AccountType.CASH) {
            throw new WalletConflictException("Wallet requires an active cash account.");
        }
    }
}
