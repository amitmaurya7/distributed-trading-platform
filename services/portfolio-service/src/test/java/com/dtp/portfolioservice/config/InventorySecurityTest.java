package com.dtp.portfolioservice.config;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InventorySecurityTest {
    @Test
    void reusedCredentialCannotEnableTwoRoles() {
        String key = (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "");
        assertThatThrownBy(() -> new InventorySecurity().reservations(null, key, key))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
