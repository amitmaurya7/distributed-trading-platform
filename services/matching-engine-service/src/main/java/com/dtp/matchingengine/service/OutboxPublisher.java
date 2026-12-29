package com.dtp.matchingengine.service;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.errors.SerializationException;
import org.apache.kafka.common.serialization.StringSerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Component
@ConditionalOnProperty(name="outbox.enabled", havingValue="true")
class OutboxPublisher {
    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);
    private final OutboxStore store;
    private final Environment env;
    private final int batch, timeout;
    private final long lease, initial, maximum;
    private final Map<String,String> topics;
    private final java.util.concurrent.ScheduledExecutorService worker =
            Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("outbox").factory());
    private Producer<String,String> producer;

    OutboxPublisher(OutboxStore store, Environment env) {
        this.store = store;
        this.env = env;
        batch = Math.clamp(env.getProperty("OUTBOX_BATCH_SIZE",Integer.class,20),1,100);
        timeout = Math.clamp(env.getProperty("OUTBOX_TIMEOUT_MS",Integer.class,10000),1000,60000);
        lease = Math.max(3L * timeout,env.getProperty("OUTBOX_LEASE_MS",Long.class,60000L));
        initial = Math.clamp(env.getProperty("OUTBOX_BACKOFF_MS",Long.class,1000L),200L,3600000L);
        maximum = Math.clamp(env.getProperty("OUTBOX_MAX_BACKOFF_MS",Long.class,300000L),initial,3600000L);
        topics = Map.of("ORDER", env.getProperty("OUTBOX_ORDERS_TOPIC","dtp.orders.v1"),
                        "TRADE", env.getProperty("OUTBOX_TRADES_TOPIC","dtp.trades.v1"));
    }

    @PostConstruct
    void start() {
        long delay = Math.max(100L,env.getProperty("OUTBOX_POLL_MS",Long.class,1000L));
        worker.scheduleWithFixedDelay(this::poll,0,delay,TimeUnit.MILLISECONDS);
    }

    // Construct lazily so DNS, credentials and Kafka availability never gate application startup.
    Producer<String,String> connect() {
        return new KafkaProducer<>(Map.of(
                "bootstrap.servers",env.getRequiredProperty("KAFKA_BOOTSTRAP_SERVERS"),
                "security.protocol",env.getProperty("OUTBOX_SECURITY_PROTOCOL","SSL"),
                "acks","all","enable.idempotence",true,"max.in.flight.requests.per.connection",1,
                "retries",3,"max.block.ms",timeout,"delivery.timeout.ms",timeout,
                "request.timeout.ms",timeout/2,"linger.ms",0),new StringSerializer(),new StringSerializer());
    }

    void poll() {
        try {
            for (int i=0; i<batch && !worker.isShutdown(); i++) {
                var event = store.claim(lease);
                if (event == null) return;
                publish(event);
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException unavailable) {
            // An uncertain DB update must leave the lease recoverable.
            log.warn("event=outbox_storage_unavailable");
            io.micrometer.core.instrument.Metrics.counter("dtp.publication", "outcome", "storage_failure").increment();
        }
    }

    void publish(OutboxStore.Event event) throws InterruptedException {
        try {
            if (event.json() == null) throw new SerializationException("Invalid envelope");
            if (producer == null) producer = connect();
            producer.send(new ProducerRecord<>(topics.get(event.aggregate()),event.key(),event.json()))
                    .get(timeout,TimeUnit.MILLISECONDS);
        } catch (ExecutionException failure) {
            failed(event,failure.getCause());
            return;
        } catch (TimeoutException | RuntimeException failure) {
            failed(event,failure);
            return;
        }
        store.complete(event,"PUBLISHED",null,0);
        io.micrometer.core.instrument.Metrics.counter("dtp.publication", "outcome", "published").increment();
    }

    private void failed(OutboxStore.Event event, Throwable cause) {
        if (cause instanceof SerializationException || cause instanceof RecordTooLargeException) {
            store.complete(event,"QUARANTINED","INVALID_RECORD",0);
            log.error("event=outbox_quarantined id={}",event.id());
            io.micrometer.core.instrument.Metrics.counter("dtp.publication", "outcome", "quarantined").increment();
        } else {
            long cap = Math.min(maximum,initial << Math.min(20,event.attempt()-1));
            long delay = ThreadLocalRandom.current().nextLong(cap/2,cap+1);
            store.complete(event,"PENDING","SEND_UNCERTAIN",delay);
            log.warn("event=outbox_retry id={} attempt={}",event.id(),event.attempt());
            io.micrometer.core.instrument.Metrics.counter("dtp.publication", "outcome", "retry").increment();
        }
    }

    @PreDestroy
    void close() {
        worker.shutdown();
        worker.close();
        if (producer != null) producer.close(Duration.ofMillis(timeout));
    }
}
