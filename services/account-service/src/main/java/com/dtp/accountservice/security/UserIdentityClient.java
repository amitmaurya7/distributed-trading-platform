package com.dtp.accountservice.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Set;

@Component
public class UserIdentityClient {

    private final RestClient client;
    private final URI profile;

    public UserIdentityClient(@Value("${user-service.base-url}") URI origin,
                              @Value("${user-service.connect-timeout}") Duration connectTimeout,
                              @Value("${user-service.read-timeout}") Duration readTimeout) {
        if (origin.getHost() == null || !Set.of("http", "https").contains(origin.getScheme())
                || origin.getUserInfo() != null || origin.getQuery() != null || origin.getFragment() != null
                || !Set.of("", "/").contains(origin.getPath())) {
            throw new IllegalArgumentException("User Service must be configured with a trusted HTTP(S) origin");
        }
        if (!connectTimeout.isPositive() || !readTimeout.isPositive()) {
            throw new IllegalArgumentException("User Service timeouts must be positive");
        }
        profile = origin.resolve("/api/v1/users/me");
        var http = HttpClient.newBuilder()
                .connectTimeout(connectTimeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(readTimeout);
        client = RestClient.builder().requestFactory(factory).build();
    }

    public long verify(String token) {
        try {
            JsonNode body = client.get().uri(profile)
                    .headers(headers -> headers.setBearerAuth(token))
                    .accept(MediaType.APPLICATION_JSON)
                    .retrieve()
                    .onStatus(status -> status.value() == 401 || status.value() == 403, (request, response) -> {
                        throw new BadCredentialsException("Authentication failed.");
                    })
                    .onStatus(status -> status.value() != 200, (request, response) -> {
                        throw new IdentityUnavailableException();
                    })
                    .body(JsonNode.class);
            // The authenticated profile endpoint only returns currently ACTIVE users.
            JsonNode id = body == null ? null : body.get("id");
            if (id == null || !id.isIntegralNumber() || !id.canConvertToLong() || id.longValue() <= 0) {
                throw new IdentityUnavailableException();
            }
            return id.longValue();
        } catch (RestClientException ex) {
            // Do not propagate HTTP headers or upstream error bodies into authentication logs.
            throw new IdentityUnavailableException();
        }
    }
}
