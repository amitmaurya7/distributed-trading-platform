package com.dtp.accountservice.repository;

import com.dtp.accountservice.entity.WalletTransaction;
import com.dtp.accountservice.enums.TransactionType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

public interface WalletTransactionRepository extends JpaRepository<WalletTransaction, Long> {
    @Query(value = "select coalesce(sum(amount),0) from wallet_reservations where account_id=:accountId and state='HELD'", nativeQuery = true)
    BigDecimal heldForOrders(long accountId);

    @Query("""
            select w from WalletTransaction w where w.account.id = :accountId
            and w.transactionType = :type and w.referenceId = :key and w.balanceAfter is not null
            """)
    Optional<WalletTransaction> findOutcome(long accountId, TransactionType type, String key);

    List<WalletTransaction> findByAccountIdOrderByCreatedAtDescIdDesc(long accountId, Pageable page);
}
