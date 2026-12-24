package com.dtp.accountservice.config;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReservationSecurityTest {
    @Test
    void reusedCredentialCannotEnableTwoRoles() {
        String key = (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "");
        assertThatThrownBy(() -> new ReservationSecurity().reservations(null, key, key))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
