package com.dtp.accountservice.service;

import org.springframework.stereotype.Component;

import java.util.UUID;

@Component
public class AccountNumberGenerator {
    public String next() {
        return "TRD-" + UUID.randomUUID();
    }
}
