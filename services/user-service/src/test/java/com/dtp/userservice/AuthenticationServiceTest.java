package com.dtp.userservice;

import com.dtp.userservice.dto.request.LoginRequest;
import com.dtp.userservice.dto.response.LoginResponse;
import com.dtp.userservice.entity.User;
import com.dtp.userservice.enums.UserStatus;
import com.dtp.userservice.repository.UserRepository;
import com.dtp.userservice.service.AuthenticationService;
import com.dtp.userservice.service.TokenService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AuthenticationServiceTest {

    @Mock UserRepository users;
    @Mock PasswordEncoder encoder;
    @Mock TokenService tokens;
    private AuthenticationService service;
    private final LoginRequest request = new LoginRequest(" SAM@Example.ORG ", " test input ");
    private final User user = new User();

    @BeforeEach
    void setUp() {
        when(encoder.encode(anyString())).thenReturn("dummy-hash");
        service = new AuthenticationService(users, encoder, tokens);
        user.setPassword("stored-hash");
        ReflectionTestUtils.setField(user, "id", 42L);
    }

    @Test
    void normalizesEmailAndPreservesPasswordWhitespace() {
        when(users.findByEmail("sam@example.org")).thenReturn(Optional.of(user));
        when(encoder.matches(" test input ", "stored-hash")).thenReturn(true);
        var response = new LoginResponse("test-token", "Bearer", 900);
        when(tokens.issue(42L)).thenReturn(response);

        assertThat(service.login(request)).isSameAs(response);
        assertThat(request.toString()).doesNotContain(request.password(), request.email());
        assertThat(response.toString()).doesNotContain(response.accessToken());
    }

    @Test
    void unknownEmailStillIncursOnePasswordCheck() {
        when(users.findByEmail(request.email())).thenReturn(Optional.empty());
        assertRejected();
        verify(encoder).matches(request.password(), "dummy-hash");
    }

    @Test
    void incorrectPasswordCannotIssueToken() {
        when(users.findByEmail(request.email())).thenReturn(Optional.of(user));
        when(encoder.matches(request.password(), "stored-hash")).thenReturn(false);
        assertRejected();
    }

    @ParameterizedTest
    @EnumSource(value = UserStatus.class, mode = EnumSource.Mode.EXCLUDE, names = "ACTIVE")
    void nonActiveAccountsCannotLogInOrUseExistingTokens(UserStatus status) {
        user.setStatus(status);
        when(users.findByEmail(request.email())).thenReturn(Optional.of(user));
        when(encoder.matches(request.password(), "stored-hash")).thenReturn(true);
        assertRejected();
        when(users.findById(42L)).thenReturn(Optional.of(user));
        assertThatThrownBy(() -> service.profile(42L)).isInstanceOf(BadCredentialsException.class);
    }

    private void assertRejected() {
        assertThatThrownBy(() -> service.login(request))
                .isInstanceOf(BadCredentialsException.class).hasMessage("Invalid credentials");
        verifyNoInteractions(tokens);
    }
}
