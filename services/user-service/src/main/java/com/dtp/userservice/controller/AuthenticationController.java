package com.dtp.userservice.controller;

import com.dtp.userservice.config.ActiveUserAuthentication;
import com.dtp.userservice.dto.request.LoginRequest;
import com.dtp.userservice.dto.response.LoginResponse;
import com.dtp.userservice.dto.response.UserProfileResponse;
import com.dtp.userservice.service.AuthenticationService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class AuthenticationController {

    private final AuthenticationService authentication;

    public AuthenticationController(AuthenticationService authentication) {
        this.authentication = authentication;
    }

    @PostMapping("/api/v1/auth/login")
    public LoginResponse login(@Valid @RequestBody LoginRequest request) {
        return authentication.login(request);
    }

    @GetMapping("/api/v1/users/me")
    public UserProfileResponse me(ActiveUserAuthentication principal) {
        return principal.profile();
    }
}
