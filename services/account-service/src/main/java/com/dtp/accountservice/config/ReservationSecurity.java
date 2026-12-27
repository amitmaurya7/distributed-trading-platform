package com.dtp.accountservice.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.server.resource.authentication.BearerTokenAuthenticationToken;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.preauth.PreAuthenticatedAuthenticationToken;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;

@Configuration(proxyBeanMethods = false)
public class ReservationSecurity {
    @Bean
    @Order(1)
    SecurityFilterChain reservations(HttpSecurity http, org.springframework.core.env.Environment env,
             @Value("${ORDER_RESERVATION_TOKEN:}") String token,
                                     @Value("${PORTFOLIO_ACCOUNT_TOKEN:}") String portfolio)
            throws Exception {
        if (!token.isEmpty() && token.equals(portfolio)) {
            throw new IllegalArgumentException("Internal service credentials must be distinct");
        }
        boolean enabled = token.matches("[a-fA-F0-9]{64}");
        boolean lookupEnabled = portfolio.matches("[a-fA-F0-9]{64}");
        String settlement = env.getProperty("SETTLEMENT_TOKEN", "");
        if (!settlement.isEmpty() && (!settlement.matches("[a-f0-9]{64}") ||
                java.util.stream.Stream.of("ORDER_RESERVATION_TOKEN", "ORDER_SHARE_TOKEN", "MATCHING_TOKEN",
                        "PORTFOLIO_ACCOUNT_TOKEN", "JWT_SECRET_BASE64").anyMatch(k -> settlement.equals(env.getProperty(k))))) {
            throw new IllegalArgumentException("Expected a distinct settlement credential");
        }
        AuthenticationManager manager = authentication -> {
            String supplied = ((BearerTokenAuthenticationToken) authentication).getToken();
            if (!settlement.isEmpty() && MessageDigest.isEqual(settlement.getBytes(StandardCharsets.UTF_8),
                    supplied.getBytes(StandardCharsets.UTF_8))) {
                return new PreAuthenticatedAuthenticationToken("settlement", null,
                        List.of(new SimpleGrantedAuthority("execution:settle")));
            }
            if (lookupEnabled && MessageDigest.isEqual(portfolio.getBytes(StandardCharsets.UTF_8),
                    supplied.getBytes(StandardCharsets.UTF_8))) {
                return new PreAuthenticatedAuthenticationToken("portfolio-service", null,
                        List.of(new SimpleGrantedAuthority("account:eligibility")));
            }
            if (!enabled || !MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8),
                    supplied.getBytes(StandardCharsets.UTF_8))) {
                throw new BadCredentialsException("Invalid service identity");
            }
            return new PreAuthenticatedAuthenticationToken("order-service", null,
                    List.of(new SimpleGrantedAuthority("wallet:reserve")));
        };
        return http.securityMatcher("/internal/**")
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(org.springframework.http.HttpMethod.POST, "/internal/v1/settlements/*/CAPTURE", "/internal/v1/settlements/*/PAYOUT")
                        .hasAuthority("execution:settle")
                        .requestMatchers(HttpMethod.POST, "/internal/v1/reservations/*/*").hasAuthority("wallet:reserve")
                        .requestMatchers(HttpMethod.POST, "/internal/v1/account-eligibility").hasAuthority("account:eligibility")
                        .anyRequest().denyAll())
                .oauth2ResourceServer(resource -> resource.authenticationManagerResolver(request -> manager))
                .build();
    }
}
