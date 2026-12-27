package com.dtp.portfolioservice.config;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InventorySecurityTest {
    @Test
    void reusedCredentialCannotEnableTwoRoles() {
        String key = (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "");
        assertThatThrownBy(() -> new InventorySecurity().reservations(null, new org.springframework.mock.env.MockEnvironment(), key, key))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsSharedOrWeakSettlementToken() {
        var key = UUID.randomUUID().toString().replace("-", "").repeat(2);
        for (var value : new String[]{"short", key}) {
            var env = new org.springframework.mock.env.MockEnvironment().withProperty("SETTLEMENT_TOKEN", value)
                    .withProperty("MATCHING_TOKEN", key);
            assertThatThrownBy(() -> new InventorySecurity().reservations(null, env, "", ""))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
