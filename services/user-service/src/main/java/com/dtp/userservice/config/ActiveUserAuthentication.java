package com.dtp.userservice.config;

import com.dtp.userservice.dto.response.UserProfileResponse;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.util.List;

// Keep the validated JWT as principal and reuse the current account snapshot for /me.
public final class ActiveUserAuthentication extends JwtAuthenticationToken {

    private final UserProfileResponse profile;

    ActiveUserAuthentication(Jwt jwt, UserProfileResponse profile) {
        super(jwt, List.of());
        this.profile = profile;
    }

    public UserProfileResponse profile() {
        return profile;
    }
}
