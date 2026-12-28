package com.dtp.matchingengine.service;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;

import static com.dtp.matchingengine.service.AuditEventTest.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AuditLoopTest {
    @Test
    void failedPartitionDoesNotAdvanceOrBlockNeighbor() throws Exception {
        var store = mock(AuditStore.class);
        var metrics = new SimpleMeterRegistry();
        var app = new AuditConsumer(store,metrics,new MockEnvironment().withProperty("AUDIT_BACKOFF_MS","200"));
        var consumer = mock(Consumer.class);
        var dlq = mock(Producer.class);
        var loop = app.new Loop(consumer,dlq);
        var order = new TopicPartition(ORDERS,0);
        var trade = new TopicPartition(TRADES,0);
        var first = record(ORDERS,"42",ORDER,4);
        var second = record(ORDERS,"42",cancellation(),5);
        var id = UUID.randomUUID();
        var executed = record(TRADES,id.toString(),trade(id,false),7);
        when(consumer.poll(any(java.time.Duration.class))).thenReturn(new ConsumerRecords<>(
                Map.of(order,List.of(first,second),trade,List.of(executed)),Map.of()));
        when(consumer.assignment()).thenReturn(Set.of(order));
        when(consumer.currentLag(order)).thenReturn(OptionalLong.of(2));
        when(store.append(any(),any(),eq(first))).thenThrow(new org.springframework.dao.QueryTimeoutException("test"))
                .thenReturn(AuditStore.Outcome.PROCESSED);
        when(store.append(any(),any(),eq(executed))).thenReturn(AuditStore.Outcome.PROCESSED);
        var lag = new AtomicLong();
        loop.tick(lag);
        assertThat(lag.get()).isEqualTo(2);
        verify(consumer).seek(order,4L);
        verify(consumer).pause(Set.of(order));
        verify(consumer).commitSync(eq(Map.of(trade,new OffsetAndMetadata(8))),any());
        verify(consumer,times(1)).commitSync(anyMap(),any());
        verify(store,never()).append(any(),any(),eq(second));
        assertThat(loop.handle(order,first)).isTrue();
        verifyNoInteractions(dlq);
        app.close();
    }

    @Test
    void malformedOversizeAndNullStayRedacted() throws Exception {
        var store = mock(AuditStore.class);
        var app = new AuditConsumer(store,new SimpleMeterRegistry(),new MockEnvironment());
        Producer<String,String> dlq = mock(Producer.class);
        when(dlq.send(any())).thenAnswer(call -> {
            ProducerRecord<String,String> record = call.getArgument(0);
            assertThat(record.topic()).isEqualTo("dtp.orders.dlq.v1");
            assertThat(record.value()).contains("INVALID").doesNotContain("private").hasSizeLessThan(600);
            return CompletableFuture.completedFuture(null);
        });
        var loop = app.new Loop(mock(Consumer.class),dlq);
        var topic = new TopicPartition(ORDERS,0);
        assertThat(loop.handle(topic,new ConsumerRecord<>(ORDERS,0,1,null,null))).isTrue();
        assertThat(loop.handle(topic,record(ORDERS,"private","private".repeat(4000),2))).isTrue();
        verifyNoInteractions(store);
        app.close();
    }

    @Test
    void configurationAndBoundedShutdown() throws Exception {
        assertThatThrownBy(() -> new AuditConsumer(null,new SimpleMeterRegistry(),
                new MockEnvironment().withProperty("AUDIT_ORDERS_DLQ",TRADES)))
                .isInstanceOf(IllegalArgumentException.class);
        var env = new MockEnvironment().withProperty("AUDIT_SHUTDOWN_MS","1000");
        var metrics = new SimpleMeterRegistry();
        var app = new AuditConsumer(null,metrics,env);
        app.start(); // Missing bootstrap configuration cannot prevent service startup.
        org.awaitility.Awaitility.await().until(() -> metrics.counter("audit.records","outcome","rejoin").count() > 0);
        app.close();
    }
}
