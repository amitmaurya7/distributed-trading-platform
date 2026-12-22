package com.dtp.accountservice.dto.request;

import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.math.BigDecimal;

@JsonDeserialize(using = WalletAmountRequest.Reader.class)
public record WalletAmountRequest(@NotNull @Positive @Digits(integer = 15, fraction = 4) BigDecimal amount) {

    // Read exactly one amount before Jackson can coerce strings or overwrite duplicate fields.
    static class Reader extends ValueDeserializer<WalletAmountRequest> {
        @Override
        public WalletAmountRequest deserialize(JsonParser parser, DeserializationContext context) {
            if (!parser.hasToken(JsonToken.START_OBJECT) || !"amount".equals(parser.nextName())
                    || !parser.nextToken().isNumeric()) {
                return context.reportInputMismatch(WalletAmountRequest.class, "Expected a numeric amount");
            }
            String literal = parser.getString();
            if (!literal.matches("[0-9]{1,15}([.][0-9]{1,4})?") || parser.nextToken() != JsonToken.END_OBJECT) {
                return context.reportInputMismatch(WalletAmountRequest.class, "Expected a single decimal amount");
            }
            return new WalletAmountRequest(new BigDecimal(literal));
        }
    }
}
