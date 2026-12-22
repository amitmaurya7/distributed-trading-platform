package com.dtp.accountservice.dto.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

public record AccountCreationRequest(
        @NotBlank @Pattern(regexp = "CASH") String accountType
) {}
