package com.dtp.userservice.dto.response;

public record LoginResponse(String accessToken, String tokenType, long expiresIn) {
    @Override
    public String toString() {
        return "LoginResponse[redacted]";
    }
}
