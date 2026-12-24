package com.dtp.orderservice.exception;

import org.springframework.http.HttpStatus;

public class PlacementException extends RuntimeException {
    private final HttpStatus status;

    public PlacementException(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }

    public HttpStatus status() {
        return status;
    }

    public static PlacementException uncertain() {
        return new PlacementException(HttpStatus.SERVICE_UNAVAILABLE,
                "Placement unconfirmed. Retry with the same Idempotency-Key.");
    }
}
