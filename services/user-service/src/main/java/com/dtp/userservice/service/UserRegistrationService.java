package com.dtp.userservice.service;

import com.dtp.userservice.dto.request.UserRegistrationRequest;
import com.dtp.userservice.dto.response.UserRegistrationResponse;
import com.dtp.userservice.entity.User;
import com.dtp.userservice.exception.DuplicateEmailException;
import com.dtp.userservice.repository.UserRepository;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class UserRegistrationService {

    private static final String POSTGRES_UNIQUE_VIOLATION = "23505";
    private static final String USERS_EMAIL_CONSTRAINT = "users_email_key";

    private final UserRepository users;
    private final PasswordEncoder encoder;

    public UserRegistrationService(UserRepository users, PasswordEncoder encoder) {
        this.users = users;
        this.encoder = encoder;
    }

    // Keep hashing outside a transaction. Spring Data owns the saveAndFlush transaction.
    @Transactional(propagation = Propagation.NEVER)
    public UserRegistrationResponse register(UserRegistrationRequest request) {
        if (users.existsByEmail(request.email())) {
            throw new DuplicateEmailException();
        }

        User user = new User();
        user.setFirstName(request.firstName());
        user.setLastName(request.lastName());
        user.setEmail(request.email());
        user.setPhoneNumber(request.phoneNumber());
        user.setPassword(encoder.encode(request.password()));

        try {
            User saved = users.saveAndFlush(user);
            return new UserRegistrationResponse(saved.getId(), saved.getFirstName(),
                    saved.getLastName(), saved.getEmail(), saved.getStatus());
        } catch (DataIntegrityViolationException ex) {
            if (ex.getCause() instanceof ConstraintViolationException violation
                    && POSTGRES_UNIQUE_VIOLATION.equals(violation.getSQLState())
                    && USERS_EMAIL_CONSTRAINT.equals(violation.getConstraintName())) {
                throw new DuplicateEmailException(ex);
            }
            throw ex;
        }
    }
}
