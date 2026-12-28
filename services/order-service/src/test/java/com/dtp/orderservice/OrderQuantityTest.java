package com.dtp.orderservice;

import com.dtp.orderservice.dto.response.OrderResponse;
import com.dtp.orderservice.entity.Order;
import com.dtp.orderservice.enums.OrderStatus;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

class OrderQuantityTest {
    @Test
    void settledCommittedAndCancelledAreDisjoint() {
        var order = Order.acceptedSell(1,2,3,BigDecimal.TEN,BigDecimal.ONE);
        ReflectionTestUtils.setField(order,"id",1L);
        ReflectionTestUtils.setField(order,"claimedQuantity",BigDecimal.valueOf(7));
        order.setFilledQuantity(BigDecimal.valueOf(4));
        order.setStatus(OrderStatus.MATCHED_PENDING_SETTLEMENT);
        var dto = OrderResponse.from(order);
        assertThat(dto.filledQuantity()).isEqualByComparingTo("4");
        assertThat(dto.committedUnsettledQuantity()).isEqualByComparingTo("3");
        assertThat(dto.remainingQuantity()).isEqualByComparingTo("3");
        order.setStatus(OrderStatus.CANCELLING);
        assertThat(OrderResponse.from(order).remainingQuantity()).isZero();
        ReflectionTestUtils.setField(order,"cancelledQuantity",BigDecimal.valueOf(3));
        order.setStatus(OrderStatus.CANCEL_PENDING_SETTLEMENT);
        assertThat(OrderResponse.from(order).cancelledQuantity()).isEqualByComparingTo("3");
        assertThat(OrderResponse.from(order).committedUnsettledQuantity()).isEqualByComparingTo("3");
        assertThat(OrderResponse.from(order).remainingQuantity()).isZero();
    }
}
