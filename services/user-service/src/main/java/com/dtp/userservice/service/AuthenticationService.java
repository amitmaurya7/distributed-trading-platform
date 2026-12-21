package com.dtp.userservice.service;

import com.dtp.userservice.dto.request.LoginRequest;
import com.dtp.userservice.dto.response.LoginResponse;
import com.dtp.userservice.dto.response.UserProfileResponse;
import com.dtp.userservice.entity.User;
import com.dtp.userservice.enums.UserStatus;
import com.dtp.userservice.repository.UserRepository;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.util.UUID;

@Service
public class AuthenticationService {

    private final UserRepository users;
    private final PasswordEncoder encoder;
    private final TokenService tokens;
    private final String dummyHash;

    public AuthenticationService(UserRepository users, PasswordEncoder encoder, TokenService tokens) {
        this.users = users;
        this.encoder = encoder;
        this.tokens = tokens;
        this.dummyHash = encoder.encode(UUID.randomUUID().toString());
    }

    public LoginResponse login(LoginRequest request) {
        var user = users.findByEmail(request.email());
        // Perform the same adaptive password check for missing and disabled accounts.
        String hash = user.map(User::getPassword).orElse(dummyHash);
        boolean matches = encoder.matches(request.password(), hash);
        User active = user.filter(u -> matches && u.getStatus() == UserStatus.ACTIVE)
                .orElseThrow(() -> new BadCredentialsException("Invalid credentials"));
        return tokens.issue(active.getId());
    }

    public UserProfileResponse profile(long id) {
        User user = users.findById(id)
                .filter(u -> u.getStatus() == UserStatus.ACTIVE)
                .orElseThrow(() -> new BadCredentialsException("Invalid credentials"));
        return new UserProfileResponse(user.getId(), user.getFirstName(), user.getLastName(), user.getEmail());
    }
}
