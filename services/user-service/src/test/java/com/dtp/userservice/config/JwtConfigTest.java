package com.dtp.userservice.config;

import com.dtp.userservice.service.TokenService;
import jakarta.validation.Validation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwtException;

import javax.crypto.KeyGenerator;
import java.time.Instant;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JwtConfigTest {

    private final JwtConfig config = new JwtConfig();

    @ParameterizedTest
    @ValueSource(strings = {"", "not-base64!", "YQ=="})
    void failsClosedForMissingMalformedOrShortKey(String input) {
        assertThatThrownBy(() -> config.signingKey(input)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void limitsConfiguredLifetimeToOneHour() {
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            var validator = factory.getValidator();
            assertThat(validator.validate(new JwtProperties("issuer", 0))).isNotEmpty();
            assertThat(validator.validate(new JwtProperties("issuer", 3600))).isEmpty();
            assertThat(validator.validate(new JwtProperties("issuer", 3601))).isNotEmpty();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing-issued", "future-issued", "missing-id", "blank-id", "too-long", "zero-user"})
    void rejectsSignedTokensOutsideTheAccessTokenContract(String invalid) throws Exception {
        var bytes = KeyGenerator.getInstance("HmacSHA256").generateKey().getEncoded();
        var key = config.signingKey(Base64.getEncoder().encodeToString(bytes));
        var decoder = config.jwtDecoder(key, new JwtProperties("issuer", 120));
        Instant now = Instant.now();
        var claims = JwtClaimsSet.builder().issuer("issuer")
                .subject(invalid.equals("zero-user") ? "0" : "42")
                .expiresAt(now.plusSeconds(invalid.equals("too-long") ? 180 : 90));
        if (!invalid.equals("missing-issued")) {
            claims.issuedAt(invalid.equals("future-issued") ? now.plusSeconds(30) : now);
        }
        if (!invalid.equals("missing-id")) {
            claims.id(invalid.equals("blank-id") ? " " : "test-id");
        }
        var params = JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims.build());
        var token = config.jwtEncoder(key).encode(params).getTokenValue();
        assertThatThrownBy(() -> decoder.decode(token)).isInstanceOf(JwtException.class);
    }

    @Test
    void rejectsAnotherAlgorithmEvenWithTheSameKeyAndRejectsRetiredKeys() throws Exception {
        var bytes = KeyGenerator.getInstance("HmacSHA512").generateKey().getEncoded();
        var key = config.signingKey(Base64.getEncoder().encodeToString(bytes));
        var properties = new JwtProperties("issuer", 120);
        var old = config.jwtDecoder(key, properties);
        var service = new TokenService(config.jwtEncoder(key), properties);
        var valid = service.issue(42L).accessToken();
        var claims = JwtClaimsSet.builder().claims(map -> map.putAll(old.decode(valid).getClaims())).build();
        var alternate = org.springframework.security.oauth2.jwt.NimbusJwtEncoder
                .withSecretKey(new javax.crypto.spec.SecretKeySpec(bytes, "HmacSHA512"))
                .algorithm(MacAlgorithm.HS512).build().encode(JwtEncoderParameters.from(
                        JwsHeader.with(MacAlgorithm.HS512).build(), claims)).getTokenValue();
        assertThatThrownBy(() -> old.decode(alternate)).isInstanceOf(JwtException.class);
        var replacement = KeyGenerator.getInstance("HmacSHA256").generateKey();
        var rotated = config.jwtDecoder(replacement, properties);
        assertThatThrownBy(() -> rotated.decode(valid)).isInstanceOf(JwtException.class);
        var reissued = new TokenService(config.jwtEncoder(replacement), properties).issue(42L);
        assertThat(rotated.decode(reissued.accessToken()).getSubject()).isEqualTo("42");
    }

    @Test
    void customIssuerAndLifetimeAreUsedAndEachTokenHasItsOwnIdentifier() throws Exception {
        var bytes = KeyGenerator.getInstance("HmacSHA256").generateKey().getEncoded();
        var key = config.signingKey(Base64.getEncoder().encodeToString(bytes));
        var properties = new JwtProperties("custom-issuer", 120);
        var service = new TokenService(config.jwtEncoder(key), properties);
        var decoder = config.jwtDecoder(key, properties);
        var response = service.issue(23L);
        var first = decoder.decode(response.accessToken());
        var second = decoder.decode(service.issue(23L).accessToken());

        assertThat(response.expiresIn()).isEqualTo(120);
        assertThat(first.getExpiresAt()).isEqualTo(first.getIssuedAt().plusSeconds(120));
        assertThat(first.getClaimAsString("iss")).isEqualTo("custom-issuer");
        assertThat(first.getId()).isNotBlank().isNotEqualTo(second.getId());
    }
}
