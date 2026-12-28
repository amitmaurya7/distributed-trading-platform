package com.dtp.matchingengine.service;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.env.MockEnvironment;

import java.io.DataInputStream;

// Runs only in a disposable child JVM. Neither connection details nor secrets appear in argv.
public final class CrashPublisher {
    public static void main(String[] args) throws Exception {
        var in = new DataInputStream(System.in);
        var db = new JdbcTemplate(new DriverManagerDataSource(in.readUTF(),in.readUTF(),in.readUTF()));
        var env = new MockEnvironment().withProperty("KAFKA_BOOTSTRAP_SERVERS",in.readUTF())
                .withProperty("OUTBOX_SECURITY_PROTOCOL","PLAINTEXT");
        var store = new OutboxStore(db) {
            @Override int complete(Event event, String state, String error, long delay) {
                if (!state.equals("PUBLISHED")) throw new AssertionError("No broker acknowledgement");
                if (args[0].equals("ACK")) Runtime.getRuntime().halt(42);
                int changed = super.complete(event,state,error,delay);
                if (changed == 1) Runtime.getRuntime().halt(42);
                throw new AssertionError("Lease lost");
            }
        };
        var publisher = new OutboxPublisher(store,env);
        if (args[0].equals("BEFORE")) Runtime.getRuntime().halt(42);
        var event = store.claim(60000);
        if (event == null) throw new AssertionError("No claim");
        if (args[0].equals("CLAIM")) Runtime.getRuntime().halt(42);
        if (args[0].equals("SEND")) {
            publisher.connect().send(new ProducerRecord<>("dtp.trades.v1",event.key(),event.json()));
            Runtime.getRuntime().halt(42);
        }
        publisher.publish(event);
    }
}
