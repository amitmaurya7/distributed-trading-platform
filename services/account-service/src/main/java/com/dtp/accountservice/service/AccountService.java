package com.dtp.accountservice.service;

import com.dtp.accountservice.dto.response.AccountResponse;
import com.dtp.accountservice.entity.Account;
import com.dtp.accountservice.enums.AccountType;
import com.dtp.accountservice.exception.AccountNotFoundException;
import com.dtp.accountservice.exception.AccountNumberConflictException;
import com.dtp.accountservice.repository.AccountRepository;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
public class AccountService {

    private static final String UNIQUE_VIOLATION = "23505";
    private static final String ACCOUNT_NUMBER_KEY = "accounts_account_number_key";

    private final AccountRepository accounts;
    private final AccountNumberGenerator numbers;

    public AccountService(AccountRepository accounts, AccountNumberGenerator numbers) {
        this.accounts = accounts;
        this.numbers = numbers;
    }

    @Transactional
    public AccountResponse createCashAccount(long ownerId) {
        Account account = new Account(ownerId, numbers.next(), AccountType.CASH);
        try {
            return AccountResponse.from(accounts.saveAndFlush(account));
        } catch (DataIntegrityViolationException ex) {
            if (ex.getCause() instanceof ConstraintViolationException violation
                    && UNIQUE_VIOLATION.equals(violation.getSQLState())
                    && ACCOUNT_NUMBER_KEY.equals(violation.getConstraintName())) {
                throw new AccountNumberConflictException(ex);
            }
            throw ex;
        }
    }

    @Transactional(readOnly = true)
    public List<AccountResponse> list(long ownerId) {
        return accounts.findAllByUserIdOrderByIdAsc(ownerId).stream().map(AccountResponse::from).toList();
    }

    @Transactional(readOnly = true)
    public AccountResponse get(long ownerId, long id) {
        return accounts.findByIdAndUserId(id, ownerId)
                .map(AccountResponse::from)
                .orElseThrow(AccountNotFoundException::new);
    }
}
