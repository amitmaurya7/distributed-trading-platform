package com.dtp.accountservice;

import com.dtp.accountservice.entity.Account;
import com.dtp.accountservice.enums.AccountStatus;
import com.dtp.accountservice.enums.AccountType;
import com.dtp.accountservice.exception.AccountNotFoundException;
import com.dtp.accountservice.repository.AccountRepository;
import com.dtp.accountservice.service.AccountNumberGenerator;
import com.dtp.accountservice.service.AccountService;
import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.SQLException;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AccountServiceTest {

    @Mock AccountRepository accounts;
    @Mock AccountNumberGenerator numbers;
    @InjectMocks AccountService service;

    @Test
    void onlyUsesVerifiedIdAndServerDefaults() {
        when(numbers.next()).thenReturn("TRD-test");
        when(accounts.saveAndFlush(any())).thenAnswer(invocation -> {
            Account row = invocation.getArgument(0);
            assertThat(row.getUserId()).isEqualTo(51L);
            assertThat(row.getAccountNumber()).isEqualTo("TRD-test");
            assertThat(row.getAccountType()).isEqualTo(AccountType.CASH);
            assertThat(row.getStatus()).isEqualTo(AccountStatus.ACTIVE);
            assertThat(row.getAvailableBalance()).isZero();
            assertThat(row.getBlockedBalance()).isZero();
            ReflectionTestUtils.setField(row, "id", 17L);
            return row;
        });
        var response = service.createCashAccount(51L);
        assertThat(response.id()).isEqualTo(17L);
        assertThat(response.availableBalance().scale()).isEqualTo(4);
    }

    @Test
    void missingOwnershipNeverFallsBackToAnUnscopedQuery() {
        when(accounts.findByIdAndUserId(10L, 51L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.get(51L, 10L)).isInstanceOf(AccountNotFoundException.class);
        verifyNoMoreInteractions(accounts);
    }

    @ParameterizedTest
    @CsvSource({"23505, accounts_pkey", "23503, fk_accounts_user", "23514, accounts_account_number_key"})
    void doesNotMisclassifyUnrelatedDatabaseErrors(String state, String constraint) {
        var cause = new ConstraintViolationException("Insert failed", new SQLException("Error", state), constraint);
        var original = new DataIntegrityViolationException("Database error", cause);
        when(accounts.saveAndFlush(any())).thenThrow(original);
        assertThatThrownBy(() -> service.createCashAccount(51L)).isSameAs(original);
    }
}
