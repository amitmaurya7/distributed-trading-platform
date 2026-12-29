package com.dtp.gateway;

import java.net.URI;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class TrafficLimitsTest {
    @Test
    void originsAndAddresses() {
        for (var invalid : Set.of("http://example.org", "ftp://localhost", "https://host/path",
                "https://host?x", "https://user@host", "//localhost", "https://*")) {
            assertThatThrownBy(() -> EdgeSettings.validate(URI.create(invalid))).isInstanceOf(IllegalArgumentException.class);
        }
        EdgeSettings.validate(URI.create("https://example.org"));
        var host = URI.create("http://127.0.0.1");
        var settings = new EdgeSettings(Map.of("user",host,"market",host,"portfolio",host,"account",host,"order",host),
                Set.of(),Set.of("::1","127.0.0.1"),64,2,100,500,1,1,1,1);
        var limits = new TrafficLimits(settings);
        assertThat(limits.client("127.0.0.1","192.0.2.2")).isEqualTo("192.0.2.2");
        assertThat(limits.client("::1",null)).isEqualTo("::1");
        assertThat(limits.client("::1","bad,client")).isEqualTo("::1");
        assertThat(limits.client("192.0.2.1","1.1.1.1")).isEqualTo("192.0.2.1");
        long now = System.nanoTime();
        for (var bucket : PublicRoutes.Budget.values()) {
            assertThat(limits.retrySeconds(bucket,"peer",now)).isZero();
            assertThat(limits.retrySeconds(bucket,"peer",now)).isPositive();
        }
        assertThat(limits.retrySeconds(PublicRoutes.Budget.AUTH,"peer",now+TimeUnit.MINUTES.toNanos(1))).isZero();
    }
}
