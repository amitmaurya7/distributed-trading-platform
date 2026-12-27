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
            assertThatThrownBy(() -> config.internal(null, invalid, "", secret, "", null, true))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
