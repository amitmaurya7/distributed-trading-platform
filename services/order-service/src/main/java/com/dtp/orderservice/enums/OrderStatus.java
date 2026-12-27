package com.dtp.orderservice.enums;

public enum OrderStatus {
    PENDING,
    MATCHING,
    MATCHED_PENDING_SETTLEMENT,
    PARTIALLY_FILLED,
    FILLED,
    CANCELLING,
    CANCELLED,
    REJECTED
}