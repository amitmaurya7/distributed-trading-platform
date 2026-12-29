package com.dtp.portfolioservice.client;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.stereotype.Component;
import org.springframework.util.Assert;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Component
public class PortfolioClient {
    public record Scope(long owner, Map<Long, Boolean> accounts) {
        @Override public String toString() { return "Portfolio principal"; }
    }

    public static final class AuthorizationUnavailable extends AuthenticationException {
        AuthorizationUnavailable() { super("Portfolio authorization unavailable"); }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Profile(long id) {}
    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Account(long id, String status, String accountType) {
        boolean eligible() {
            Assert.isTrue(id > 0, "Invalid account");
            return "ACTIVE".equals(status) && "CASH".equals(accountType);
        }
    }
    private record Quote(String symbol, BigDecimal price, String quoteStatus,
                         String priceSource, String instrumentStatus) {}

    private final URI users;
    private final URI accounts;
    private final URI market;
    private final Duration timeout;
    private final HttpClient http;
    private final ObjectMapper mapper;
    private final MeterRegistry meters;

    public PortfolioClient(@Value("${portfolio.user-origin}") URI users,
                           @Value("${inventory.account-origin}") URI accounts,
                           @Value("${portfolio.market-origin}") URI market,
                           @Value("${inventory.connect-timeout}") Duration connect,
                           @Value("${inventory.read-timeout}") Duration read,
                           ObjectMapper mapper, MeterRegistry meters) {
        Stream.of(users, accounts, market).forEach(origin -> AccountEligibility.validate(origin, connect, read));
        this.users = users;
        this.accounts = accounts;
        this.market = market;
        this.timeout = read;
        this.mapper = mapper;
        this.meters = meters;
        http = HttpClient.newBuilder().connectTimeout(connect).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    public Scope verify(String token) {
        try {
            long owner = get(users.resolve("/api/v1/users/me"), token, Profile.class).id();
            Assert.isTrue(owner > 0, "Invalid identity");
            Account[] owned = get(accounts.resolve("/api/v1/accounts/me"), token, Account[].class);
            return new Scope(owner, Stream.of(owned).collect(Collectors.toUnmodifiableMap(Account::id, Account::eligible)));
        } catch (BadCredentialsException denied) {
            throw denied;
        } catch (RuntimeException failure) {
            meters.counter("portfolio.authorization.failure").increment();
            throw new AuthorizationUnavailable();
        }
    }

    public BigDecimal price(String symbol) {
        Assert.isTrue(symbol.matches("[a-zA-Z0-9][a-zA-Z0-9.&_-]{0,29}"), "Invalid symbol");
        Quote quote = get(market.resolve("/api/v1/market/quotes/" + symbol), null, Quote.class);
        Assert.isTrue(symbol.equals(quote.symbol()), "Symbol mismatch");
        Assert.isTrue("SIMULATED".equals(quote.priceSource()), "Unsupported source");
        Assert.isTrue("ACTIVE".equals(quote.instrumentStatus()), "Inactive instrument");
        Assert.isTrue("AVAILABLE".equals(quote.quoteStatus()), "Unavailable quote");
        var price = quote.price();
        Assert.isTrue(price.signum() > 0, "Invalid price");
        Assert.isTrue(price.scale() >= 0 && price.scale() <= 4, "Invalid scale");
        price = price.setScale(4);
        Assert.isTrue(price.precision() <= 19, "Invalid precision");
        return price;
    }

    private <T> T get(URI uri, String token, Class<T> type) {
        var request = HttpRequest.newBuilder(uri).timeout(timeout).header("Accept", "application/json");
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        var response = http.sendAsync(request.build(), HttpResponse.BodyHandlers.ofByteArray())
                .orTimeout(timeout.toMillis(), TimeUnit.MILLISECONDS).join();
        if (Set.of(401, 403).contains(response.statusCode())) {
            throw new BadCredentialsException("Authentication failed");
        }
        Assert.isTrue(response.statusCode() == 200, "Unexpected service status");
        return mapper.readValue(response.body(), type);
    }

    @PreDestroy
    void close() {
        http.close();
    }
}
