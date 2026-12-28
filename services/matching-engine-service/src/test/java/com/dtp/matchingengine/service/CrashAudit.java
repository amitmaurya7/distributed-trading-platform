package com.dtp.matchingengine.service;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.env.MockEnvironment;

import java.io.DataInputStream;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static com.dtp.matchingengine.service.AuditIntegrationTest.*;

/** Child JVM only. Halt immediately after durable handling and before commitSync. */
public class CrashAudit {
    public static void main(String[] args) throws Exception {
        var input = new DataInputStream(System.in);
        var source = new DriverManagerDataSource(input.readUTF(),input.readUTF(),input.readUTF());
        var address = input.readUTF();
        var store = context(source).getBean(AuditStore.class);
        var metrics = new SimpleMeterRegistry();
        var app = new AuditConsumer(store,metrics,new MockEnvironment());
        var consumer = reader(address);
        consumer.assign(List.of(OP));
        var writer = new KafkaProducer<>(Map.of("bootstrap.servers",address,"acks","all"),
                new StringSerializer(),new StringSerializer());
        var loop = app.new Loop(consumer,writer);
        for (int i=0;i<20;i++) {
            for (var record : consumer.poll(Duration.ofSeconds(1))) {
                String expected = args[0].equals("DB") ? "PROCESSED" : "dlq_success";
                if (loop.handle(OP,record) && metrics.counter("audit.records","outcome",expected).count()==1)
                    Runtime.getRuntime().halt(42);
                throw new AssertionError("Expected durable handoff");
            }
        }
        throw new AssertionError("Missing source record");
    }
}
