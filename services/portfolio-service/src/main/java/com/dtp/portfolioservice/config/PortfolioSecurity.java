package com.dtp.portfolioservice.config;

import com.dtp.portfolioservice.client.PortfolioClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.server.resource.authentication.BearerTokenAuthenticationToken;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.preauth.PreAuthenticatedAuthenticationToken;
import tools.jackson.databind.ObjectMapper;

import java.util.Collections;
import java.util.List;

@Configuration(proxyBeanMethods = false)
public class PortfolioSecurity {
    @Bean
    @Order(1)
    SecurityFilterChain portfolio(HttpSecurity http, PortfolioClient client, ObjectMapper mapper) throws Exception {
        AuthenticationEntryPoint failure = (request, response, error) -> {
            var status = HttpStatus.UNAUTHORIZED;
            if (error instanceof PortfolioClient.AuthorizationUnavailable) {
                status = HttpStatus.SERVICE_UNAVAILABLE;
            } else {
                response.setHeader("WWW-Authenticate", "Bearer");
            }
            response.setStatus(status.value());
            response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
            mapper.writeValue(response.getOutputStream(), ProblemDetail.forStatusAndDetail(status,
                    "Portfolio authorization failed."));
        };
        return http.securityMatcher("/api/v1/portfolio/**")
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth.requestMatchers(HttpMethod.GET, "/api/v1/portfolio/**")
                        .hasAuthority("portfolio:read").anyRequest().denyAll())
                .exceptionHandling(errors -> errors.authenticationEntryPoint(failure))
                .oauth2ResourceServer(resource -> resource.authenticationEntryPoint(failure)
                        .authenticationManagerResolver(request -> authentication -> {
                            String token = ((BearerTokenAuthenticationToken) authentication).getToken();
                            if (Collections.list(request.getHeaders("Authorization")).size() != 1
                                    || !token.matches("[A-Za-z0-9_-]+[.][A-Za-z0-9_-]+[.][A-Za-z0-9_-]+")) {
                                throw new BadCredentialsException("Expected one user JWT");
                            }
                            return new PreAuthenticatedAuthenticationToken(client.verify(token), null,
                                    List.of(new SimpleGrantedAuthority("portfolio:read")));
                        })).build();
    }
}
