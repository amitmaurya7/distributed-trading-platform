package com.dtp.portfolioservice.client;

import com.dtp.portfolioservice.service.ShareReservations.Eligibility;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Set;

@Component
public class AccountEligibility {
    private record Lookup(long ownerId, long accountId) {}
    private record Decision(long ownerId, long accountId, Eligibility eligibility) {}
    private final RestClient client;
    private final String token;

    public AccountEligibility(@Value("${inventory.account-origin}") URI origin,
                              @Value("${inventory.connect-timeout}") Duration connect,
                              @Value("${inventory.read-timeout}") Duration read,
                              @Value("${PORTFOLIO_ACCOUNT_TOKEN:}") String token) {
        validate(origin, connect, read);
        var http = HttpClient.newBuilder().connectTimeout(connect).followRedirects(HttpClient.Redirect.NEVER).build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(read);
        client = RestClient.builder().baseUrl(origin.toString()).requestFactory(factory).build();
        this.token = token;
    }

    static void validate(URI origin, Duration connect, Duration read) {
        if (origin.getHost() == null || origin.getUserInfo() != null || origin.getQuery() != null
                || origin.getFragment() != null || !Set.of("", "/").contains(origin.getPath())
                || !connect.isPositive() || !read.isPositive()) {
            throw new IllegalArgumentException("Invalid service origin or timeout");
        }
        if (!"https".equals(origin.getScheme()) && !("http".equals(origin.getScheme())
                && Set.of("localhost", "127.0.0.1", "[::1]").contains(origin.getHost()))) {
            throw new IllegalArgumentException("Remote service origins require HTTPS");
        }
    }

    public Eligibility verify(long owner, long account) {
        if (!token.matches("[a-fA-F0-9]{64}")) {
            throw new IllegalStateException();
        }
        Decision result = client.post().uri("/internal/v1/account-eligibility")
                .headers(h -> h.setBearerAuth(token)).body(new Lookup(owner, account))
                .retrieve().onStatus(s -> s.value() != 200, (req, res) -> { throw new IllegalStateException(); })
                .body(Decision.class);
        if (result == null || result.ownerId() != owner || result.accountId() != account || result.eligibility() == null) {
            throw new IllegalStateException();
        }
        return result.eligibility();
    }
}
