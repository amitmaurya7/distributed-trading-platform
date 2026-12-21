package com.dtp.userservice;

import com.dtp.userservice.dto.request.UserRegistrationRequest;
import com.dtp.userservice.dto.response.UserRegistrationResponse;
import com.dtp.userservice.entity.User;
import com.dtp.userservice.enums.UserStatus;
import com.dtp.userservice.exception.DuplicateEmailException;
import com.dtp.userservice.repository.UserRepository;
import com.dtp.userservice.service.UserRegistrationService;
import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class UserRegistrationServiceTest {

    @Mock UserRepository users;
    @Mock PasswordEncoder encoder;
    @InjectMocks UserRegistrationService service;

    private final UserRegistrationRequest request = new UserRegistrationRequest(
            "Sam", "Lee", "  SAM@Example.ORG ", " test password ", "+123456789");

    @Test
    void checksAndSavesCanonicalEmailAndOnlyPassesTheHashToPersistence() {
        when(encoder.encode(request.password())).thenReturn("encoded-value");
        when(users.saveAndFlush(any(User.class))).thenAnswer(invocation -> {
            User user = invocation.getArgument(0);
            assertThat(user.getEmail()).isEqualTo("sam@example.org");
            assertThat(user.getPhoneNumber()).isEqualTo(request.phoneNumber());
            assertThat(user.getPassword()).isEqualTo("encoded-value");
            ReflectionTestUtils.setField(user, "id", 42L);
            return user;
        });

        assertThat(service.register(request)).isEqualTo(new UserRegistrationResponse(
                42L, "Sam", "Lee", "sam@example.org", UserStatus.ACTIVE));
        verify(users).existsByEmail("sam@example.org");
    }

    @Test
    void rejectsExistingEmailBeforeHashingOrSaving() {
        when(users.existsByEmail("sam@example.org")).thenReturn(true);
        assertThatThrownBy(() -> service.register(request)).isInstanceOf(DuplicateEmailException.class);
        verify(users).existsByEmail("sam@example.org");
        verifyNoMoreInteractions(users);
        verifyNoInteractions(encoder);
    }

    @Test
    void preservesTheEmailConstraintFailureBehindASafeMessage() {
        var failure = integrityFailure("23505", "users_email_key");
        when(users.saveAndFlush(any(User.class))).thenThrow(failure);

        assertThatThrownBy(() -> service.register(request))
                .isInstanceOf(DuplicateEmailException.class)
                .hasMessage("Email is already registered.")
                .hasCause(failure);
    }

    @ParameterizedTest
    @CsvSource({"23505, users_pkey", "23514, users_email_key"})
    void requiresBothUniqueViolationAndEmailConstraint(String state, String constraint) {
        var failure = integrityFailure(state, constraint);
        when(users.saveAndFlush(any(User.class))).thenThrow(failure);

        assertThatThrownBy(() -> service.register(request)).isSameAs(failure);
    }

    @Test
    void unrelatedIntegrityErrorsAreNotReportedAsDuplicates() {
        var failure = new DataIntegrityViolationException("Unrelated constraint");
        when(users.saveAndFlush(any(User.class))).thenThrow(failure);
        assertThatThrownBy(() -> service.register(request)).isSameAs(failure);
    }

    private DataIntegrityViolationException integrityFailure(String state, String constraint) {
        var cause = new ConstraintViolationException(
                "Insert failed", new SQLException("Database error", state), constraint);
        return new DataIntegrityViolationException("Persistence failed", cause);
    }
}
