package com.dtp.matchingengine.service;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.UUID;

/** Strict DTP-014 v1 boundary. No application object binding or polymorphism. */
record AuditEvent(UUID id, String type, String aggregate, String key, int sequence, Instant time, String json) {
    static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    static JsonNode decode(byte[] bytes) throws CharacterCodingException {
        require(bytes.length <= 16384);
        return JSON.readTree(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString());
    }

    static UUID identity(JsonNode node) {
        return uuid(text(node,"eventId"));
    }

    static AuditEvent validate(JsonNode node, ConsumerRecord<byte[],byte[]> record, String orders, String trades) {
        require(node.size() == 9);
        require(node.path("schemaVersion").equals(JSON.getNodeFactory().numberNode(1)));
        String type = text(node,"eventType");
        String aggregate = text(node,"aggregateType");
        String key = text(node,"aggregateId");
        require(java.util.Arrays.equals(record.key(),key.getBytes(StandardCharsets.UTF_8)));
        String timestamp = text(node,"occurredAt");
        require(timestamp.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}[.][0-9]{6}Z"));
        Instant time = LocalDateTime.parse(timestamp.substring(0,26)).toInstant(ZoneOffset.UTC);
        var payload = node.path("payload");
        int sequence;
        switch (type) {
            case "ORDER_PLACED" -> {
                sequence = 1;
                require(payload.size()==4);
                positiveId(text(payload,"instrumentId"));
                require(Set.of("BUY","SELL").contains(text(payload,"side")));
                amount(payload,"quantity");
                amount(payload,"limitPrice");
            }
            case "ORDER_CANCELLED" -> {
                sequence = 2;
                require(payload.size()==2);
                amount(payload,"cancelledQuantity");
                decimal(payload,"committedQuantity");
            }
            case "TRADE_EXECUTED", "TRADE_SETTLED" -> {
                sequence = type.equals("TRADE_EXECUTED") ? 1 : 2;
                require(payload.size()==6);
                positiveId(text(payload,"instrumentId"));
                String buy = text(payload,"buyOrderId");
                String sell = text(payload,"sellOrderId");
                positiveId(buy);
                positiveId(sell);
                require(!buy.equals(sell));
                var value = amount(payload,"quantity").multiply(amount(payload,"price"));
                require(value.compareTo(amount(payload,"totalAmount"))==0);
            }
            default -> throw new IllegalArgumentException();
        }
        if (type.startsWith("ORDER_")) {
            require("ORDER".equals(aggregate));
            require(record.topic().equals(orders));
            positiveId(key);
        } else {
            require("TRADE".equals(aggregate));
            require(record.topic().equals(trades));
            uuid(key);
        }
        require(node.path("aggregateSequence").equals(JSON.getNodeFactory().numberNode(sequence)));
        String producer = type.equals("TRADE_SETTLED") ? "matching-engine-service" : "order-service";
        require(producer.equals(text(node,"producerService")));
        return new AuditEvent(identity(node),type,aggregate,key,sequence,time,node.toString());
    }

    private static String text(JsonNode node, String name) {
        var field = node.path(name);
        require(field.isString());
        return field.asString();
    }

    private static UUID uuid(String value) {
        UUID id = UUID.fromString(value);
        require(id.toString().equals(value));
        return id;
    }

    private static void positiveId(String value) {
        require(value.matches("[1-9][0-9]{0,18}"));
        Long.parseLong(value);
    }

    private static BigDecimal decimal(JsonNode body, String name) {
        String value = text(body,name);
        require(value.matches("(0|[1-9][0-9]{0,14})[.][0-9]{4}"));
        return new BigDecimal(value);
    }

    private static BigDecimal amount(JsonNode body, String name) {
        var value = decimal(body,name);
        require(value.signum()>0);
        return value;
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException();
    }
}
