package com.dtp.userservice;

import com.dtp.userservice.enums.UserStatus;
import com.dtp.userservice.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.KeyGenerator;
import java.security.Principal;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "management.health.redis.enabled=false")
@Import({PostgresTestConfig.class, JwtTestConfig.class, AuthenticationIntegrationTest.Probe.class})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ExtendWith(OutputCaptureExtension.class)
class AuthenticationIntegrationTest {

    private static final String PROBE = "/api/v1/test/account";

    // No account checks in the test controller: the security chain must enforce them.
    @RestController
    static class Probe {
        @GetMapping(PROBE)
        String account(Principal principal) {
            return principal.getName();
        }
    }

    private static final String LOGIN = "/api/v1/auth/login";
    private static final String ME = "/api/v1/users/me";
    private static final String ISSUER = "distributed-trading-platform";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @MockitoSpyBean UserRepository users;
    @Autowired JwtDecoder decoder;
    @Autowired JwtEncoder encoder;

    @Test
    void registerLoginAndRetrieveOnlyTheAuthenticatedProfile(CapturedOutput output) throws Exception {
        String email = UUID.randomUUID() + "@example.org";
        String password = UUID.randomUUID().toString();
        mvc.perform(post("/api/v1/users/register").contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsBytes(Map.of("email", email, "password", password, "firstName", "Sam"))))
                .andExpect(status().isCreated());
        var user = users.findByEmail(email).orElseThrow();

        rejectLogin(email, "invalid-input");
        rejectLogin("unknown@example.org", password);
        var result = login(" " + email.toUpperCase(Locale.ROOT) + " ", password)
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andReturn();
        assertThat(result.getRequest().getSession(false)).isNull();
        var body = mapper.readTree(result.getResponse().getContentAsByteArray());
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("accessToken", "tokenType", "expiresIn");
        assertThat(body.get("tokenType").asString()).isEqualTo("Bearer");
        assertThat(body.get("expiresIn").asLong()).isEqualTo(900L);
        String token = body.get("accessToken").asString();
        Jwt jwt = decoder.decode(token);
        assertThat(jwt.getHeaders().get("alg")).isEqualTo("HS256");
        assertThat(jwt.getClaims()).containsOnlyKeys("iss", "sub", "iat", "exp", "jti");
        assertThat(jwt.getClaimAsString("iss")).isEqualTo(ISSUER);
        assertThat(jwt.getSubject()).isEqualTo(user.getId().toString());
        assertThat(jwt.getIssuedAt()).isBeforeOrEqualTo(Instant.now());
        assertThat(jwt.getExpiresAt()).isEqualTo(jwt.getIssuedAt().plusSeconds(900));
        assertThat(UUID.fromString(jwt.getId())).isNotNull();

        mvc.perform(get(ME).header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(content().json("""
                        {"id":%d,"firstName":"Sam","lastName":null,"email":"%s"}
                        """.formatted(user.getId(), email), JsonCompareMode.STRICT));

        mvc.perform(get("/actuator/info").header("Authorization", "Bearer " + token))
                .andExpect(status().isForbidden());
        mvc.perform(get("/actuator/health/db").header("Authorization", "Bearer " + token))
                .andExpect(status().isForbidden());

        mvc.perform(get(ME).header("Authorization", "Bearer " + token, "Bearer " + token))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.detail").value("Authentication failed."));
        user.setStatus(UserStatus.BLOCKED);
        users.saveAndFlush(user);
        rejectLogin(email, password);
        rejectToken(token);
        assertFalse(output.getAll().contains("invalid-input"));
        assertFalse(output.getAll().contains(email));
        assertFalse(output.getAll().contains(password));
        assertFalse(output.getAll().contains(user.getPassword()));
        assertFalse(output.getAll().contains(token));
    }

    @ParameterizedTest
    @ValueSource(strings = {"BLOCKED", "SUSPENDED", "INACTIVE", "DELETED"})
    void previouslyIssuedTokenRequiresAnActiveAccountOnEveryRoute(String change) throws Exception {
        String email = UUID.randomUUID() + "@example.org";
        String password = UUID.randomUUID().toString();
        mvc.perform(post("/api/v1/users/register").contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsBytes(Map.of("email", email, "password", password, "firstName", "Jo"))))
                .andExpect(status().isCreated());
        var user = users.findByEmail(email).orElseThrow();
        var result = login(email, password).andExpect(status().isOk()).andReturn();
        String bearer = "Bearer " + mapper.readTree(result.getResponse().getContentAsByteArray())
                .get("accessToken").asString();
        mvc.perform(get(PROBE).header("Authorization", bearer))
                .andExpect(status().isOk()).andExpect(content().string(user.getId().toString()));
        mvc.perform(get(ME).header("Authorization", bearer)).andExpect(status().isOk());

        if (change.equals("DELETED")) {
            users.delete(user);
        } else {
            user.setStatus(UserStatus.valueOf(change));
            users.saveAndFlush(user);
        }

        for (String path : new String[]{PROBE, ME, "/actuator/info"}) {
            mvc.perform(get(path).header("Authorization", bearer))
                    .andExpect(status().isUnauthorized())
                    .andExpect(header().string("WWW-Authenticate", "Bearer"))
                    .andExpect(jsonPath("$.detail").value("Authentication failed."));
        }
    }

    @Test
    void rejectsExpiredWrongIssuerMissingExpiryInvalidSubjectAndWrongSignature() throws Exception {
        var otherKey = KeyGenerator.getInstance("HmacSHA256").generateKey();
        var otherEncoder = NimbusJwtEncoder.withSecretKey(otherKey).algorithm(MacAlgorithm.HS256).build();
        Instant now = Instant.now();
        Instant future = now.plusSeconds(600);
        rejectInvalidToken(sign(encoder, ISSUER, "1", now.minusSeconds(5)));
        rejectInvalidToken(sign(encoder, "wrong-issuer", "1", future));
        rejectInvalidToken(sign(encoder, ISSUER, "1", null));
        rejectInvalidToken(sign(encoder, ISSUER, "invalid", future));
        rejectInvalidToken(sign(otherEncoder, ISSUER, "1", future));
        rejectInvalidToken("malformed");
        verifyNoInteractions(users);
    }

    @Test
    void accountLookupOutagePropagatesInsteadOfBecomingAnAuthenticationFailure() {
        var outage = new DataAccessResourceFailureException("Test database unavailable");
        doThrow(outage).when(users).findById(42L);
        String token = sign(encoder, ISSUER, "42", Instant.now().plusSeconds(300));

        // MockMvc propagates unhandled filter failures to the caller instead of a servlet error dispatch.
        var thrown = assertThrows(DataAccessResourceFailureException.class,
                () -> mvc.perform(get(PROBE).header("Authorization", "Bearer " + token)));
        assertThat(thrown).isSameAs(outage);
    }

    @Test
    void requiresBearerByDefaultAndAllowsHealth() throws Exception {
        mvc.perform(get(ME)).andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate", "Bearer"));
        mvc.perform(get(PROBE)).andExpect(status().isUnauthorized());
        mvc.perform(get("/actuator/health/db")).andExpect(status().isUnauthorized());
        mvc.perform(get("/actuator/health/readiness")).andExpect(status().isOk());
        mvc.perform(get("/actuator/info")).andExpect(status().isUnauthorized());
        mvc.perform(get("/actuator/health")).andExpect(status().isOk());
        mvc.perform(get("/actuator/health/liveness")).andExpect(status().isOk());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{", "{\"email\":\"bad\",\"password\":\"password-input\"}",
            "{\"email\":\"sam@example.org\",\"password\":\" \"}"})
    void rejectsInvalidInput(String input) throws Exception {
        mvc.perform(post(LOGIN).contentType(MediaType.APPLICATION_JSON).content(input))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(content().string(not(containsString("password-input"))));
    }

    private ResultActions login(String email, String password) throws Exception {
        return mvc.perform(post(LOGIN).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsBytes(Map.of("email", email, "password", password))));
    }

    private void rejectLogin(String email, String password) throws Exception {
        login(email, password).andExpect(status().isUnauthorized())
                .andExpect(content().json("""
                        {"status":401,"title":"Unauthorized","detail":"Authentication failed.",
                         "instance":"/api/v1/auth/login"}
                        """, JsonCompareMode.STRICT));
    }

    private void rejectInvalidToken(String token) throws Exception {
        // Verify decoder rejection independently of whether the subject exists in PostgreSQL.
        assertThrows(JwtException.class, () -> decoder.decode(token));
        rejectToken(token);
    }

    private void rejectToken(String token) throws Exception {
        mvc.perform(get(ME).header("Authorization", "Bearer " + token))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.detail").value("Authentication failed."));
    }

    private String sign(JwtEncoder signer, String issuer, String subject, Instant expiry) {
        var claims = JwtClaimsSet.builder().issuer(issuer).subject(subject).id(UUID.randomUUID().toString())
                .issuedAt(Instant.now().minusSeconds(60));
        if (expiry != null) {
            claims.expiresAt(expiry);
        }
        var header = JwsHeader.with(MacAlgorithm.HS256).build();
        return signer.encode(JwtEncoderParameters.from(header, claims.build())).getTokenValue();
    }
}
