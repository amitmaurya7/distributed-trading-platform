package com.dtp.matchingengine.service;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;

import java.util.UUID;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;

class AuditEventTest {
    static final String ORDERS = "dtp.orders.v1", TRADES = "dtp.trades.v1";
    static final String ORDER = """
            {"eventId":"30237fbc-27cf-4d5c-8752-e25a87603a66","eventType":"ORDER_PLACED",
             "schemaVersion":1,"producerService":"order-service","aggregateType":"ORDER",
             "aggregateId":"42","aggregateSequence":1,"occurredAt":"2026-01-01T00:00:00.000001Z",
             "payload":{"instrumentId":"1","side":"BUY","quantity":"3.0000","limitPrice":"10.0000"}}
            """;

    static String cancellation() {
        return ORDER.substring(0,ORDER.indexOf("\"payload\"")).replace("ORDER_PLACED","ORDER_CANCELLED")
                .replace("a66","a67").replace("Sequence\":1","Sequence\":2")
                + "\"payload\":{\"cancelledQuantity\":\"1.0000\",\"committedQuantity\":\"2.0000\"}}";
    }

    static String trade(UUID execution,boolean settled) {
        return """
                {"eventId":"%s","eventType":"%s","schemaVersion":1,"producerService":"%s",
                 "aggregateType":"TRADE","aggregateId":"%s","aggregateSequence":%d,
                 "occurredAt":"2026-01-01T00:00:00.123456Z",
                 "payload":{"buyOrderId":"42","sellOrderId":"3","instrumentId":"1",
                 "quantity":"1.5000","price":"20.0000","totalAmount":"30.0000"}}
                """.formatted(UUID.randomUUID(), settled?"TRADE_SETTLED":"TRADE_EXECUTED",
                settled?"matching-engine-service":"order-service",execution,settled?2:1);
    }

    static ConsumerRecord<byte[],byte[]> record(String topic,String key,String body,long offset) {
        return new ConsumerRecord<>(topic,0,offset,key.getBytes(UTF_8),body.getBytes(UTF_8));
    }

    static AuditEvent parse(ConsumerRecord<byte[],byte[]> r) throws Exception {
        return AuditEvent.validate(AuditEvent.decode(r.value()),r,ORDERS,TRADES);
    }

    @Test
    void strictContract() throws Exception {
        assertThat(parse(record(ORDERS,"42",ORDER,0)).time().getNano()).isEqualTo(1000);
        assertThat(parse(record(ORDERS,"42",cancellation(),0)).sequence()).isEqualTo(2);
        var extra = cancellation().replace("\"cancelledQuantity\"", "\"unknown\":1,\"cancelledQuantity\"");
        assertThatThrownBy(() -> parse(record(ORDERS,"42",extra,0))).isInstanceOf(IllegalArgumentException.class);
        for (String[] edit : new String[][]{
                {"eventId","unknown"},{"a66","a6"},{"ORDER_PLACED","FAKE"},{"order-service","other"},
                {"\"ORDER\"","\"TRADE\""},{"BUY","SHORT"},{"3.0000","3.00"},{"3.0000","-3.0000"},
                {"10.0000","0.0000"},{"42","0"},{"42","9223372036854775808"},
                {"Version\":1","Version\":1.0"},{"Sequence\":1","Sequence\":2"},
                {"Z","+01:00"},{"01-01T","02-31T"},{"\"side\"","\"x\":1,\"side\""},
                {"\"side\"","\"side\":1,\"side\""},{"\"BUY\"","42"},{"3.0000","1234567890123456.0000"}}) {
            assertThatThrownBy(() -> parse(record(ORDERS,"42",ORDER.replace(edit[0],edit[1]),0)))
                    .as(edit[0]).isInstanceOf(Exception.class);
        }
        for (var bad : new String[]{"","{}",ORDER+" {}", "x".repeat(16385)}) {
            assertThatThrownBy(() -> parse(record(ORDERS,"42",bad,0))).isInstanceOf(Exception.class);
        }
        assertThatThrownBy(() -> parse(record(ORDERS,"43",ORDER,0))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> parse(record(TRADES,"42",ORDER,0))).isInstanceOf(IllegalArgumentException.class);
        UUID execution = UUID.randomUUID();
        for (boolean settled : new boolean[]{true,false}) {
            String body = trade(execution,settled);
            assertThat(parse(record(TRADES,execution.toString(),body,0)).sequence()).isEqualTo(settled?2:1);
            for (String bad : new String[]{body.replace("30.0000","30.0001"),
                    body.replace("\"price\"", "\"unknown\":1,\"price\""),body.replace("\"3\"","\"42\"")}) {
                assertThatThrownBy(() -> parse(record(TRADES,execution.toString(),bad,0)))
                        .isInstanceOf(IllegalArgumentException.class);
            }
        }
    }
}
