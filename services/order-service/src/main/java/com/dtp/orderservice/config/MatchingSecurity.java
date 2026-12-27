package com.dtp.orderservice.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.server.resource.authentication.BearerTokenAuthenticationToken;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.preauth.PreAuthenticatedAuthenticationToken;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import org.springframework.security.web.AuthenticationEntryPoint;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.ProblemDetail;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.ObjectMapper;

@Configuration(proxyBeanMethods = false)
class MatchingSecurity {
    @Bean
    @Order(1)
    SecurityFilterChain internal(HttpSecurity http, org.springframework.core.env.Environment env,
             @Value("${MATCHING_TOKEN:}") String token,
            @Value("${ORDER_RESERVATION_TOKEN:}") String cash, @Value("${ORDER_SHARE_TOKEN:}") String shares,
            @Value("${PORTFOLIO_ACCOUNT_TOKEN:}") String lookup, ObjectMapper mapper,
            @Value("${matching.enabled:false}") boolean enabled) throws Exception {
        if (!token.isEmpty() && (!token.matches("[0-9a-f]{64}") || List.of(cash, shares, lookup).contains(token))) {
            throw new IllegalArgumentException("Expected a distinct matching credential");
        }
        String settlement = env.getProperty("SETTLEMENT_TOKEN", "");
        if (!settlement.isEmpty() && (!settlement.matches("[a-f0-9]{64}") ||
                java.util.stream.Stream.of("ORDER_RESERVATION_TOKEN", "ORDER_SHARE_TOKEN", "MATCHING_TOKEN",
                        "PORTFOLIO_ACCOUNT_TOKEN", "JWT_SECRET_BASE64").anyMatch(k -> settlement.equals(env.getProperty(k))))) {
            throw new IllegalArgumentException("Expected a distinct settlement credential");
        }
        AuthenticationManager manager = authentication -> {
            var supplied = ((BearerTokenAuthenticationToken) authentication).getToken();
            if (!settlement.isEmpty() && MessageDigest.isEqual(settlement.getBytes(StandardCharsets.UTF_8),
                    supplied.getBytes(StandardCharsets.UTF_8))) {
                return new PreAuthenticatedAuthenticationToken("settlement", null,
                        List.of(new SimpleGrantedAuthority("execution:settle")));
            }
            if (token.isEmpty() || !MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8),
                    supplied.getBytes(StandardCharsets.UTF_8))) {
                throw new BadCredentialsException("Invalid matching credential");
            }
            return new PreAuthenticatedAuthenticationToken("matching", null,
                    List.of(new SimpleGrantedAuthority("orders:match")));
        };
        AuthenticationEntryPoint unauthorized = (request, response, error) -> {
            response.setHeader("WWW-Authenticate","Bearer");
            problem(response, mapper, HttpStatus.UNAUTHORIZED);
        };
        return http.securityMatcher("/internal/**").csrf(csrf -> csrf.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(a -> a
                        .requestMatchers(org.springframework.http.HttpMethod.POST, "/internal/v1/settlements/*/FILL")
                        .hasAuthority("execution:settle")
                        .requestMatchers("/internal/v1/matching/pairs/**")
                        .hasAuthority(enabled ? "orders:match" : "matching:disabled")
                        .requestMatchers("/internal/v1/matching/**")
                        .hasAuthority("orders:match").anyRequest().denyAll())
                .exceptionHandling(e -> e.authenticationEntryPoint(unauthorized)
                        .accessDeniedHandler((request,response,error) -> problem(response,mapper,HttpStatus.FORBIDDEN)))
                .oauth2ResourceServer(r -> r.authenticationEntryPoint(unauthorized)
                        .accessDeniedHandler((request,response,error) -> problem(response,mapper,HttpStatus.FORBIDDEN))
                        .authenticationManagerResolver(request -> manager)).build();
    }

    private static void problem(HttpServletResponse response, ObjectMapper mapper, HttpStatus status)
            throws java.io.IOException {
        response.setStatus(status.value());
        response.setContentType("application/problem+json");
        mapper.writeValue(response.getOutputStream(), ProblemDetail.forStatus(status));
    }
}
