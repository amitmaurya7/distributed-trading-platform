package com.dtp.userservice.dto.request;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.Locale;

public record UserRegistrationRequest(
        @NotBlank @Size(max = 100) @Pattern(regexp = "[^\\x00]*")
        String firstName,
        @Size(max = 100) @Pattern(regexp = "[^\\x00]*")
        String lastName,
        @NotBlank @Email @Size(max = 150)
        String email,
        @NotBlank @Size(min = 8, max = 255)
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        String password,
        @Size(max = 20)
        @Pattern(regexp = "^\\+?[0-9]{7,20}$")
        String phoneNumber
) {
    public UserRegistrationRequest {
        if (email != null) {
            email = email.strip().toLowerCase(Locale.ROOT);
        }
    }

    @Override
    public String toString() {
        return "UserRegistrationRequest[redacted]";
    }
}
