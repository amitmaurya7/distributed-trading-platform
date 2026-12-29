package com.dtp.gateway;

import io.netty.util.NetUtil;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.Assert;
import org.springframework.validation.annotation.Validated;

import java.net.URI;
import java.util.Map;
import java.util.Set;

@ConfigurationProperties("edge")
@Validated
record EdgeSettings(Map<String, URI> targets, Set<String> origins, Set<String> trustedProxies,
                    @Min(1) @Max(1048576) int maxBody, @Min(1) @Max(1024) int inFlight,
                    @Min(10) @Max(10000) int connectMs, @Min(50) @Max(60000) int timeoutMs,
                    @Positive int authLimit, @Positive int writeLimit, @Positive int readLimit,
                    @Positive int marketLimit) {
    EdgeSettings {
        Assert.isTrue(targets.keySet().equals(Set.of("user", "account", "order", "market", "portfolio")),
                "Expected five fixed service origins");
        targets.values().forEach(EdgeSettings::validate);
        origins.forEach(origin -> validate(URI.create(origin)));
        trustedProxies.forEach(ip -> Assert.isTrue(literal(ip), "Expected trusted proxy IP"));
    }

    static boolean literal(String ip) {
        return NetUtil.isValidIpV4Address(ip) || NetUtil.isValidIpV6Address(ip);
    }

    static void validate(URI uri) {
        Assert.notNull(uri.getHost(), "Host required");
        Assert.isNull(uri.getUserInfo(), "Credentials forbidden");
        Assert.isTrue(uri.toString().equals(uri.getScheme() + "://" + uri.getRawAuthority()), "Origin only");
        Assert.isTrue("https".equals(uri.getScheme()) || ("http".equals(uri.getScheme())
                && Set.of("localhost", "127.0.0.1", "[::1]").contains(uri.getHost())), "HTTPS required off loopback");
    }
}
