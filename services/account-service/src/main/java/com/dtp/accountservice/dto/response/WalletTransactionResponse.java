package com.dtp.accountservice.dto.response;

import com.dtp.accountservice.entity.WalletTransaction;
import com.dtp.accountservice.enums.TransactionStatus;
import com.dtp.accountservice.enums.TransactionType;

import java.math.BigDecimal;
import java.time.LocalDateTime;

public record WalletTransactionResponse(Long id, TransactionType type, BigDecimal amount,
                                        TransactionStatus status, String referenceId,
                                        LocalDateTime createdAt, BigDecimal balanceAfter) {
    public static WalletTransactionResponse from(WalletTransaction entry) {
        return new WalletTransactionResponse(entry.getId(), entry.getTransactionType(), entry.getAmount(),
                entry.getStatus(), entry.getReferenceId(), entry.getCreatedAt(), entry.getBalanceAfter());
    }
}
