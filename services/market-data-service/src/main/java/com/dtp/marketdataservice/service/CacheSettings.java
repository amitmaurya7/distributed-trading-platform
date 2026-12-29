package com.dtp.marketdataservice.service;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

@ConfigurationProperties("market.cache")
@Validated
public record CacheSettings(
        boolean enabled,
        @DefaultValue("v1") @Pattern(regexp = "v[1-9][0-9]{0,5}") String version,
        @DefaultValue("5") @Min(1) @Max(30) int quoteSeconds,
        @DefaultValue("300") @Min(1) @Max(900) int instrumentSeconds,
        @DefaultValue("200") @Min(10) @Max(1000) int connectMs,
        @DefaultValue("100") @Min(10) @Max(500) int operationMs) {
}
