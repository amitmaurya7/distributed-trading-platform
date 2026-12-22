package com.dtp.accountservice.exception;

public class AccountNumberConflictException extends RuntimeException {
    public AccountNumberConflictException(Throwable cause) {
        super("Account number already exists. Retry account creation.", cause);
    }
}
