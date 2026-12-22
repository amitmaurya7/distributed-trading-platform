package com.dtp.accountservice.config;

import com.dtp.accountservice.security.IdentityUnavailableException;
import com.dtp.accountservice.security.UserIdentityClient;
import jakarta.servlet.DispatcherType;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.server.resource.authentication.BearerTokenAuthenticationToken;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.preauth.PreAuthenticatedAuthenticationToken;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.List;

@Configuration(proxyBeanMethods = false)
@EnableWebSecurity
public class SecurityConfig {

    @Bean
    SecurityFilterChain accountSecurity(HttpSecurity http, UserIdentityClient identities, ObjectMapper mapper)
            throws Exception {
        AuthenticationManager manager = authentication -> {
            var bearer = (BearerTokenAuthenticationToken) authentication;
            long id = identities.verify(bearer.getToken());
            return new PreAuthenticatedAuthenticationToken(id, null, List.of());
        };
        AuthenticationEntryPoint failure = (request, response, error) -> {
            boolean unavailable = error instanceof IdentityUnavailableException;
            HttpStatus status = unavailable ? HttpStatus.SERVICE_UNAVAILABLE : HttpStatus.UNAUTHORIZED;
            var problem = ProblemDetail.forStatusAndDetail(status,
                    unavailable ? "Identity verification temporarily unavailable." : "Authentication failed.");
            problem.setInstance(URI.create(request.getRequestURI()));
            response.setStatus(status.value());
            if (!unavailable) {
                response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
            }
            response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
            mapper.writeValue(response.getOutputStream(), problem);
        };

        return http
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers(HttpMethod.GET, "/actuator/health", "/actuator/health/liveness",
                                "/actuator/health/readiness").permitAll()
                        .requestMatchers("/actuator/**").denyAll()
                        .anyRequest().authenticated())
                .exceptionHandling(errors -> errors.authenticationEntryPoint(failure))
                .oauth2ResourceServer(resource -> resource.authenticationManagerResolver(request -> manager)
                        .authenticationEntryPoint(failure))
                .build();
    }
}
