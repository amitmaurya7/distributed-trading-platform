package com.dtp.accountservice;

import com.dtp.accountservice.security.UserIdentityClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UserIdentityClientTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(1);

    @ParameterizedTest
    @ValueSource(strings = {"file:///tmp/example", "ftp://example.org", "http://user@example.org",
            "https://example.org/?query", "https://example.org/#fragment", "https://example.org/path"})
    void requiresTrustedHttpOriginWithoutExtraComponents(String input) {
        assertThatThrownBy(() -> new UserIdentityClient(URI.create(input), TIMEOUT, TIMEOUT))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsUnboundedTimeouts() {
        var origin = URI.create("http://localhost:8081");
        assertThatThrownBy(() -> new UserIdentityClient(origin, Duration.ZERO, TIMEOUT))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new UserIdentityClient(origin, TIMEOUT, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
