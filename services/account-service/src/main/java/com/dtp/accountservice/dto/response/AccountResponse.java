package com.dtp.accountservice.dto.response;

import com.dtp.accountservice.entity.Account;
import com.dtp.accountservice.enums.AccountStatus;
import com.dtp.accountservice.enums.AccountType;

import java.math.BigDecimal;

public record AccountResponse(
        Long id,
        String accountNumber,
        AccountType accountType,
        AccountStatus status,
        BigDecimal availableBalance,
        BigDecimal blockedBalance
) {
    public static AccountResponse from(Account account) {
        return new AccountResponse(account.getId(), account.getAccountNumber(), account.getAccountType(),
                account.getStatus(), account.getAvailableBalance().setScale(4), account.getBlockedBalance().setScale(4));
    }
}
