package com.dtp.orderservice.dto.request;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.math.BigDecimal;

public record PlaceOrderRequest(@Positive long accountId, @Positive long instrumentId,
                                @NotNull @Pattern(regexp = "LIMIT") String orderType,
                                @NotNull @Pattern(regexp = "BUY|SELL") String orderSide,
                                @NotNull @Positive @JsonDeserialize(using = Decimal.class) BigDecimal quantity,
                                @NotNull @Positive @JsonDeserialize(using = Decimal.class) BigDecimal price) {
    static class Decimal extends ValueDeserializer<BigDecimal> {
        @Override
        public BigDecimal deserialize(JsonParser parser, DeserializationContext context) {
            if (!parser.currentToken().isNumeric() || !parser.getString().matches("[0-9]{1,15}([.][0-9]{1,4})?")) {
                return context.reportInputMismatch(BigDecimal.class, "Expected a plain decimal");
            }
            return new BigDecimal(parser.getString()).setScale(4);
        }
    }

    public boolean sell() {
        return "SELL".equals(orderSide);
    }

    public BigDecimal reserve() {
        BigDecimal product = quantity.multiply(price).setScale(4);
        if (product.precision() > 19) {
            throw new ArithmeticException("Reservation overflow");
        }
        return product;
    }
}
