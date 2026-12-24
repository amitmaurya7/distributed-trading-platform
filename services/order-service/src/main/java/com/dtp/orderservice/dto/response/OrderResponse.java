package com.dtp.orderservice.dto.response;

import com.dtp.orderservice.entity.Order;
import com.dtp.orderservice.enums.OrderSide;
import com.dtp.orderservice.enums.OrderStatus;
import com.dtp.orderservice.enums.OrderType;

import java.math.BigDecimal;

public record OrderResponse(long id, long accountId, long instrumentId, OrderType orderType, OrderSide orderSide,
                            BigDecimal quantity, BigDecimal price, BigDecimal reservedAmount,
                            BigDecimal filledQuantity, OrderStatus status) {
    public static OrderResponse from(Order order) {
        return new OrderResponse(order.getId(), order.getAccountId(), order.getInstrumentId(), order.getOrderType(),
                order.getOrderSide(), order.getQuantity(), order.getPrice(), order.getReservedAmount(),
                order.getFilledQuantity().setScale(4), order.getStatus());
    }
}
