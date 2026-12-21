package com.dtp.userservice.config;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("jwt")
public record JwtProperties(
        @NotBlank @DefaultValue("distributed-trading-platform") String issuer,
        @Min(1) @Max(3600) @DefaultValue("900") long ttlSeconds
) {}
