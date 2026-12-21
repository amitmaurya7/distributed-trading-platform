package com.dtp.userservice.exception;

public class DuplicateEmailException extends RuntimeException {
    public DuplicateEmailException() {
        this(null);
    }

    public DuplicateEmailException(Throwable cause) {
        super("Email is already registered.", cause);
    }
}
