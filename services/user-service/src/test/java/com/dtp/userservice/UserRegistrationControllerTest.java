package com.dtp.userservice;

import com.dtp.userservice.config.SecurityConfig;
import com.dtp.userservice.controller.UserRegistrationController;
import com.dtp.userservice.dto.request.UserRegistrationRequest;
import com.dtp.userservice.dto.response.UserRegistrationResponse;
import com.dtp.userservice.enums.UserStatus;
import com.dtp.userservice.service.AuthenticationService;
import com.dtp.userservice.service.UserRegistrationService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Import(SecurityConfig.class)
@WebMvcTest(UserRegistrationController.class)
class UserRegistrationControllerTest {

    private static final String URL = "/api/v1/users/register";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @MockitoBean UserRegistrationService service;
    @MockitoBean JwtDecoder decoder;
    @MockitoBean AuthenticationService authentication;

    @Test
    void returnsOnlyPublicFieldsAndAcceptsOptionalLastName() throws Exception {
        var request = new UserRegistrationRequest("Sam", null, "sam@example.org", "12345678", "+123456789");
        when(service.register(request)).thenReturn(new UserRegistrationResponse(
                42L, "Sam", null, request.email(), UserStatus.ACTIVE));

        mvc.perform(post(URL).contentType(MediaType.APPLICATION_JSON).content("""
                {"firstName":"Sam","email":" SAM@Example.org ","password":"12345678","phoneNumber":"+123456789"}
                """))
                .andExpect(status().isCreated())
                .andExpect(content().json("""
                        {"id":42,"firstName":"Sam","lastName":null,"email":"sam@example.org","status":"ACTIVE"}
                        """, JsonCompareMode.STRICT));
    }

    @Test
    void requestCannotExposePasswordThroughLoggingOrJsonSerialization() {
        var request = new UserRegistrationRequest("Sam", null, "sam@example.org", "secret-input", null);
        assertThat(request.toString()).doesNotContain(request.password());
        assertThat(mapper.writeValueAsString(request)).doesNotContain("password", request.password());
    }

    static Stream<Map.Entry<String, String>> invalidFields() {
        return Stream.of(
                Map.entry("firstName", "  "), Map.entry("firstName", "a".repeat(101)),
                Map.entry("lastName", "b".repeat(101)),
                Map.entry("firstName", "a\0b"), Map.entry("lastName", "a\0b"),
                Map.entry("email", " "), Map.entry("email", "not-an-email"),
                Map.entry("email", "a".repeat(60) + "@" + "b".repeat(50) + "." + "c".repeat(40)),
                Map.entry("password", "        "), Map.entry("password", "short"),
                Map.entry("password", "x".repeat(256)), Map.entry("phoneNumber", "+123456"),
                Map.entry("phoneNumber", "1234567a"), Map.entry("phoneNumber", "+" + "1".repeat(20)));
    }

    @ParameterizedTest
    @MethodSource("invalidFields")
    void rejectsInvalidFieldBeforeServiceCall(Map.Entry<String, String> invalid) throws Exception {
        var body = new HashMap<>(Map.of("firstName", "Sam", "email", "sam@example.org", "password", "secret-input"));
        body.put(invalid.getKey(), invalid.getValue());

        mvc.perform(post(URL).contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(body)))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.fields", contains(invalid.getKey())))
                .andExpect(content().string(not(containsString(body.get("password")))));
        verifyNoInteractions(service);
    }

    @Test
    void reportsAllMissingRequiredFields() throws Exception {
        mvc.perform(post(URL).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fields", contains("email", "firstName", "password")));
        verifyNoInteractions(service);
    }

    @Test
    void malformedJsonDoesNotEchoSensitiveInput() throws Exception {
        mvc.perform(post(URL).contentType(MediaType.APPLICATION_JSON).content("{\"password\":\"secret-input\""))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("Invalid request body."))
                .andExpect(content().string(not(containsString("secret-input"))));
        verifyNoInteractions(service);
    }
}
