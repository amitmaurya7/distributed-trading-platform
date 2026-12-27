package com.dtp.orderservice.config;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MatchingSecurityTest {
    @Test
    void rejectsWeakAndSharedCredentialsBeforeStarting() {
        var config = new MatchingSecurity();
        String secret = UUID.randomUUID().toString().replace("-", "").repeat(2);
        for (String invalid : new String[]{"weak", secret}) {
            assertThatThrownBy(() -> config.internal(null, new org.springframework.mock.env.MockEnvironment(), invalid, "", secret, "", null, true))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void rejectsSharedOrWeakSettlementToken() {
        var key = UUID.randomUUID().toString().replace("-", "").repeat(2);
        for (var value : new String[]{"short", key}) {
            var env = new org.springframework.mock.env.MockEnvironment().withProperty("SETTLEMENT_TOKEN", value)
                    .withProperty("MATCHING_TOKEN", key);
            assertThatThrownBy(() -> new MatchingSecurity().internal(null, env, key, "", "", "", null, true))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
