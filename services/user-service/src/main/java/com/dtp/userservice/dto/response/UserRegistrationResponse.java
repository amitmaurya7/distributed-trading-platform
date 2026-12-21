package com.dtp.userservice.dto.response;

import com.dtp.userservice.enums.UserStatus;

public record UserRegistrationResponse(
        Long id,
        String firstName,
        String lastName,
        String email,
        UserStatus status
) {}
