package com.dtp.accountservice.security;

import org.springframework.security.core.AuthenticationException;

public final class IdentityUnavailableException extends AuthenticationException {
    public IdentityUnavailableException() {
        super("Identity verification temporarily unavailable.");
    }
}
