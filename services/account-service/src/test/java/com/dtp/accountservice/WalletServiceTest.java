package com.dtp.accountservice;

import com.dtp.accountservice.entity.Account;
import com.dtp.accountservice.entity.WalletTransaction;
import com.dtp.accountservice.enums.AccountType;
import com.dtp.accountservice.enums.TransactionStatus;
import com.dtp.accountservice.repository.AccountRepository;
import com.dtp.accountservice.repository.WalletTransactionRepository;
import com.dtp.accountservice.service.WalletService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.util.Optional;

import static com.dtp.accountservice.enums.TransactionType.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class WalletServiceTest {
    private final AccountRepository accounts = mock(AccountRepository.class);
    private final WalletTransactionRepository entries = mock(WalletTransactionRepository.class);
    private final WalletService wallet = new WalletService(accounts, entries);

    @Test
    void completedSnapshotCannotBeChangedByLaterBalanceOrStatusUpdates() {
        var account = new Account(7L, "example", AccountType.CASH);
        account.setAvailableBalance(BigDecimal.TEN);
        var entry = new WalletTransaction(account, DEPOSIT, BigDecimal.TEN, "key", null);
        entry.completeWithBalance();
        account.setAvailableBalance(BigDecimal.ONE);
        assertThrows(IllegalStateException.class, entry::completeWithBalance);
        assertThrows(IllegalStateException.class, entry::fail);
        assertThrows(IllegalStateException.class, entry::cancel);
        assertThat(entry.getBalanceAfter()).isEqualByComparingTo("10");
        assertThat(entry.getStatus()).isEqualTo(TransactionStatus.COMPLETED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "0.00001", "1E+20", "1000000000000000"})
    void invalidAmountsRejectedBeforeLocking(String amount) {
        assertThrows(IllegalArgumentException.class,
                () -> wallet.apply(7, 1, WITHDRAWAL, "key", new BigDecimal(amount)));
        verifyNoInteractions(accounts, entries);
    }

    @Test
    void unsupportedOperationsCannotChangeBalances() {
        var account = new Account(7L, "example", AccountType.CASH);
        when(accounts.findForUpdateByIdAndUserId(1L, 7L)).thenReturn(Optional.of(account));
        assertThrows(IllegalArgumentException.class, () -> wallet.apply(7, 1, ORDER_BLOCK, "key", BigDecimal.ONE));
        assertThat(account.getAvailableBalance()).isZero();
        verify(entries, never()).saveAndFlush(any());
    }
}
