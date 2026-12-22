package com.dtp.userservice;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistrar;

import java.security.SecureRandom;
import java.util.Base64;

@TestConfiguration(proxyBeanMethods = false)
class JwtTestConfig {

    @Bean
    DynamicPropertyRegistrar jwtTestKey() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return registry -> registry.add("JWT_SECRET_BASE64", () -> Base64.getEncoder().encodeToString(key));
    }
}
