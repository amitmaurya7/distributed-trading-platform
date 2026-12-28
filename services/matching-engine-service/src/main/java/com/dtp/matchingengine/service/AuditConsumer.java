package com.dtp.matchingengine.service;

import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

@Component
@ConditionalOnProperty(name="audit.enabled",havingValue="true")
class AuditConsumer {
    private static final Logger log = LoggerFactory.getLogger(AuditConsumer.class);
    private final AuditStore store;
    private final MeterRegistry metrics;
    private final Environment env;
    private final String orders, trades, group;
    private final Map<String,String> destinations;
    private final int attempts, concurrency;
    private final long backoff, maximum;
    private final Duration poll, shutdown;
    private final ExecutorService workers;

    AuditConsumer(AuditStore store, MeterRegistry metrics, Environment env) {
        this.store = store;
        this.metrics = metrics;
        this.env = env;
        orders = env.getProperty("AUDIT_ORDERS_TOPIC","dtp.orders.v1");
        trades = env.getProperty("AUDIT_TRADES_TOPIC","dtp.trades.v1");
        group = env.getProperty("AUDIT_GROUP","dtp.trading-audit.v1");
        destinations = Map.of(orders,env.getProperty("AUDIT_ORDERS_DLQ","dtp.orders.dlq.v1"),
                trades,env.getProperty("AUDIT_TRADES_DLQ","dtp.trades.dlq.v1"));
        // Reject feedback loops and accidental DLQ sharing.
        Set.of(orders,trades,destinations.get(orders),destinations.get(trades));
        attempts = setting("ATTEMPTS",4,1,10);
        concurrency = setting("CONCURRENCY",1,1,8);
        backoff = setting("BACKOFF_MS",500,100,60000);
        maximum = setting("MAX_BACKOFF_MS",30000,(int)backoff,300000);
        poll = Duration.ofMillis(setting("POLL_MS",250,50,1000));
        shutdown = Duration.ofMillis(setting("SHUTDOWN_MS",15000,1000,60000));
        workers = Executors.newFixedThreadPool(concurrency, Thread.ofPlatform().name("audit-",0).factory());
    }

    private int setting(String key,int fallback,int min,int max) {
        return Math.clamp(env.getProperty("AUDIT_"+key,Integer.class,fallback),min,max);
    }

    @PostConstruct
    void start() {
        for (int i=0;i<concurrency;i++) {
            var lag = metrics.gauge("audit.lag",List.of(io.micrometer.core.instrument.Tag.of("worker",String.valueOf(i))),
                    new AtomicLong());
            workers.submit(() -> run(lag));
        }
    }

    private void run(AtomicLong lag) {
        while (!workers.isShutdown()) {
            try {
                session(lag);
            } catch (Exception failure) {
                // Abandon local positions on uncertain commits. Rejoin from Kafka's durable offsets.
                count("rejoin");
                log.warn("event=audit_rejoining");
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private void session(AtomicLong lag) {
        String servers = env.getRequiredProperty("KAFKA_BOOTSTRAP_SERVERS");
        String protocol = env.getProperty("AUDIT_SECURITY_PROTOCOL","SSL");
        int records = setting("MAX_POLL_RECORDS",1,1,5);
        var settings = Map.<String,Object>of("bootstrap.servers",servers,"security.protocol",protocol,
                "group.id",group,"enable.auto.commit",false,"auto.offset.reset","earliest",
                "allow.auto.create.topics",false,"max.poll.records",records,
                "max.poll.interval.ms",setting("MAX_POLL_INTERVAL_MS",300000,60000*records,900000),
                "default.api.timeout.ms",10000,"request.timeout.ms",10000);
        var producer = Map.<String,Object>of("bootstrap.servers",servers,"security.protocol",protocol,
                "acks","all","enable.idempotence",true,"max.block.ms",2000,"delivery.timeout.ms",4000,
                "request.timeout.ms",2000);
        try (var consumer = new KafkaConsumer<>(settings,new ByteArrayDeserializer(),new ByteArrayDeserializer());
             var dlq = new KafkaProducer<>(producer,new StringSerializer(),new StringSerializer())) {
            var loop = new Loop(consumer,dlq);
            consumer.subscribe(destinations.keySet(),loop);
            while (!workers.isShutdown()) loop.tick(lag);
        }
    }

    private void count(String outcome) {
        metrics.counter("audit.records","outcome",outcome).increment();
    }

    record Retry(int attempt,long due) {}

    final class Loop implements ConsumerRebalanceListener {
        private final Consumer<byte[],byte[]> consumer;
        private final Producer<String,String> dlq;
        private final Map<TopicPartition,Retry> retries = new HashMap<>();

        Loop(Consumer<byte[],byte[]> consumer, Producer<String,String> dlq) {
            this.consumer = consumer;
            this.dlq = dlq;
        }

        public void onPartitionsRevoked(Collection<TopicPartition> partitions) {
            retries.keySet().removeAll(partitions);
            count("revoked");
        }

        public void onPartitionsAssigned(Collection<TopicPartition> partitions) {
            count("assigned");
        }

        void tick(AtomicLong lag) {
            // Rebalance callbacks run on this thread, never commit the implicit poll position.
            consumer.resume(retries.entrySet().stream().filter(e -> System.nanoTime()-e.getValue().due()>=0)
                    .map(Map.Entry::getKey).toList());
            var batch = consumer.poll(poll);
            for (var tp : batch.partitions()) {
                for (var record : batch.records(tp)) {
                    if (!handle(tp,record)) break;
                    consumer.commitSync(Map.of(tp,new OffsetAndMetadata(record.offset()+1)),Duration.ofSeconds(4));
                    retries.remove(tp);
                }
            }
            lag.set(consumer.assignment().stream().mapToLong(tp -> consumer.currentLag(tp).orElse(0)).sum());
        }

        boolean handle(TopicPartition tp, ConsumerRecord<byte[],byte[]> record) {
            count("received");
            int attempt = retries.getOrDefault(tp,new Retry(0,0)).attempt()+1;
            long start = System.nanoTime();
            try {
                AuditEvent event;
                UUID id = null;
                try {
                    var node = AuditEvent.decode(record.value());
                    id = AuditEvent.identity(node);
                    event = AuditEvent.validate(node,record,orders,trades);
                } catch (Exception invalid) {
                    count("invalid");
                    return handoff(tp,record,id,"INVALID",attempt);
                }
                AuditStore.Outcome outcome;
                try {
                    outcome = store.append(group,event,record);
                } catch (RuntimeException failed) {
                    count("database_failure");
                    if (attempt < attempts) {
                        count("retry");
                        return defer(tp,record,attempt);
                    }
                    count("exhausted");
                    return handoff(tp,record,id,"EXHAUSTED",attempt);
                }
                count(outcome.name());
                if (outcome == AuditStore.Outcome.CONFLICT) return handoff(tp,record,id,"CONFLICT",attempt);
                return true;
            } finally {
                metrics.timer("audit.duration").record(System.nanoTime()-start,TimeUnit.NANOSECONDS);
            }
        }

        private boolean defer(TopicPartition tp, ConsumerRecord<byte[],byte[]> record,int attempt) {
            long cap = Math.min(maximum,backoff << Math.min(attempt-1,16));
            long delay = ThreadLocalRandom.current().nextLong(cap/2,cap+1);
            consumer.seek(tp,record.offset());
            consumer.pause(Set.of(tp));
            retries.put(tp,new Retry(attempt,System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(delay)));
            return false;
        }

        private boolean handoff(TopicPartition tp, ConsumerRecord<byte[],byte[]> record,UUID id,
                                String category,int attempt) {
            try {
                String key = group+"/"+tp.topic()+"/"+tp.partition()+"/"+record.offset();
                var metadata = AuditEvent.JSON.createObjectNode()
                        .put("failureId",key).put("sourceTopic",tp.topic()).put("sourcePartition",tp.partition())
                        .put("sourceOffset",record.offset()).put("eventId",Objects.toString(id,null))
                        .put("category",category).put("attempts",attempt).put("failedAt",Instant.now().toString())
                        .put("keySha256",digest(record.key())).put("valueSha256",digest(record.value()));
                dlq.send(new ProducerRecord<>(destinations.get(tp.topic()),key,metadata.toString()))
                        .get(5,TimeUnit.SECONDS);
                count("dlq_success");
                return true;
            } catch (Exception uncertain) {
                count("dlq_failure");
                log.warn("event=audit_handoff_unconfirmed");
                return defer(tp,record,attempt);
            }
        }
    }

    private static String digest(byte[] data) throws java.security.NoSuchAlgorithmException {
        return data == null ? null : HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    @PreDestroy
    void close() throws InterruptedException {
        workers.shutdown();
        if (!workers.awaitTermination(shutdown.toMillis(),TimeUnit.MILLISECONDS)) workers.shutdownNow();
    }
}
