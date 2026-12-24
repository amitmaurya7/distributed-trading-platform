package com.dtp.orderservice.service;

import com.dtp.orderservice.dto.request.PlaceOrderRequest;

import java.util.UUID;

public record Placement(UUID reference, long owner, PlaceOrderRequest request, State state, Long orderId) {
    public enum State { RESERVING, ACCEPTED, NOT_FOUND, REJECTED, RELEASING, RELEASED }
}
