package com.dtp.matchingengine.service;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import java.io.DataOutputStream;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.kafka.ConfluentKafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OutboxTest {
    final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16");
    JdbcTemplate db;
    OutboxStore store;
    DriverManagerDataSource source;
    static final String PLACED = """
            insert into domain_outbox(producer_service,aggregate_type,aggregate_id,aggregate_sequence,event_type,payload)
            values ('order-service','ORDER','42',1,'ORDER_PLACED',
              '{"quantity":"3.0000","limitPrice":"10.0000","instrumentId":"1","side":"BUY"}')
            """;
    static final String CANCEL = """
            insert into domain_outbox(producer_service,aggregate_type,aggregate_id,aggregate_sequence,event_type,payload)
            values ('order-service','ORDER','42',2,'ORDER_CANCELLED',
              '{"cancelledQuantity":"2.0000","committedQuantity":"1.0000"}')
            """;

    @BeforeAll
    void upgrade() throws Exception {
        postgres.start();
        source = new DriverManagerDataSource(postgres.getJdbcUrl(),postgres.getUsername(),postgres.getPassword());
        db = new JdbcTemplate(source);
        store = new OutboxStore(db);
        var migrations = Flyway.configure().dataSource(source)
                .locations("filesystem:../user-service/src/main/resources/db/migration");
        migrations.target("11").load().migrate();
        db.execute(Files.readString(Path.of("../order-service/src/test/settlement.sql")));
        var history = db.queryForList("select * from trades");
        migrations.target("12").load().migrate();
        assertThat(db.queryForList("select * from trades")).isEqualTo(history);
        assertThat(store.claim(10000)).isNull();
    }

    @AfterAll
    void stop() {
        postgres.close();
    }

    @BeforeEach
    void clean() {
        db.execute("truncate domain_outbox");
    }

    @Test
    void atomicAcceptanceRollback() {
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        db.execute("""
                insert into orders(id,owner_id,account_id,instrument_id,order_side,order_type,status,price,quantity)
                    values(42,1,1,1,'BUY','LIMIT','PENDING',10,3);
                insert into order_placements(reference,owner_id,request_key,account_id,instrument_id,order_side,quantity,price,retry_at)
                    values(gen_random_uuid(),1,'secret-key',1,1,'BUY',3,10,now())
                """);
        String accept = "update order_placements set state='ACCEPTED',order_id=42 where request_key='secret-key'";
        tx.executeWithoutResult(status -> {
            db.execute(accept);
            assertThat(state()).isEqualTo("PENDING");
            assertThat(new OutboxStore(new JdbcTemplate(new DriverManagerDataSource(postgres.getJdbcUrl(),
                    postgres.getUsername(),postgres.getPassword()))).claim(5000)).isNull();
            status.setRollbackOnly();
        });
        assertThat(store.claim(5000)).isNull();
        db.execute(accept);
        db.execute(accept);
        assertThatThrownBy(() -> db.execute(PLACED)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> db.execute("update domain_outbox set payload='{}'"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(store.claim(5000).json()).doesNotContain("secret-key","owner","password","token","account");
    }

    String state() {
        return db.queryForObject("select status from domain_outbox where aggregate_sequence=1",String.class);
    }

    void expire() {
        db.execute("update domain_outbox set due_at=now() where status in ('SENDING','PENDING')");
    }

    @Test
    void competingClaimsDeathAndFencing() throws Exception {
        db.execute(PLACED);
        db.execute(CANCEL);
        var gate = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            Callable<OutboxStore.Event> race = () -> {
                gate.await(5,TimeUnit.SECONDS);
                return store.claim(10000);
            };
            var a = pool.submit(race);
            var b = pool.submit(race);
            var results = Arrays.asList(a.get(),b.get());
            assertThat(results).containsOnlyOnce((OutboxStore.Event)null);
            var first = results.stream().filter(Objects::nonNull).findFirst().orElseThrow();
            assertThat(first.json()).contains("ORDER_PLACED");
            expire();
            assertThat(store.complete(first,"PUBLISHED",null,0)).isZero();
            var retry = store.claim(10000);
            assertThat(retry.id()).isEqualTo(first.id());
            assertThat(store.complete(first,"PUBLISHED",null,0)).isZero();
            assertThat(store.claim(10000)).isNull();
            assertThat(store.complete(retry,"PUBLISHED",null,0)).isOne();
            assertThat(store.claim(10000).json()).contains("ORDER_CANCELLED");
        }
    }

    @Test
    void brokerOutageThenRealReplayAfterLostDatabaseAck() throws Exception {
        db.execute(PLACED);
        db.execute(CANCEL);
        var env = new MockEnvironment().withProperty("KAFKA_BOOTSTRAP_SERVERS","127.0.0.1:1")
                .withProperty("OUTBOX_SECURITY_PROTOCOL","PLAINTEXT")
                .withProperty("OUTBOX_TIMEOUT_MS","1000").withProperty("OUTBOX_BATCH_SIZE","1");
        var offline = new OutboxPublisher(store,env);
        try {
            offline.poll();
            assertThat(state()).isEqualTo("PENDING");
            assertThat(db.queryForObject("""
                    select last_error_code='SEND_UNCERTAIN' and due_at>now() and published_at is null
                    from domain_outbox where aggregate_sequence=1
                    """,Boolean.class)).isTrue();
            assertThat(store.claim(1000)).isNull();
        } finally {
            offline.close();
        }

        try (var broker = new ConfluentKafkaContainer("confluentinc/cp-kafka:7.6.1")) {
            broker.start();
            String address = broker.getBootstrapServers();
            env.setProperty("KAFKA_BOOTSTRAP_SERVERS",address);
            env.setProperty("OUTBOX_TIMEOUT_MS","10000");
            env.setProperty("OUTBOX_BATCH_SIZE","5");
            try (var admin = Admin.create(Map.of("bootstrap.servers",address))) {
                admin.createTopics(List.of(new NewTopic("dtp.orders.v1",1,(short)1),
                        new NewTopic("dtp.trades.v1",1,(short)1))).all().get(20,TimeUnit.SECONDS);
            }
            expire();
            var broken = spy(store);
            doThrow(new IllegalStateException()).when(broken).complete(any(),eq("PUBLISHED"),isNull(),eq(0L));
            var first = new OutboxPublisher(broken,env);
            try {
                first.poll();
                verify(broken).complete(any(),eq("PUBLISHED"),isNull(),eq(0L));
                assertThat(state()).isEqualTo("SENDING");
            } finally {
                first.close();
            }
            expire();
            var restarted = new OutboxPublisher(store,env);
            try {
                restarted.start();
                for (int i=0; i<200 && published()<2; i++) Thread.sleep(100);
                assertThat(published()).isEqualTo(2);
            } finally {
                restarted.close();
            }
            assertThat(store.claim(1000)).isNull();
            try (var consumer = new KafkaConsumer<>(Map.of("bootstrap.servers",address,
                    "group.id",UUID.randomUUID().toString(),"auto.offset.reset","earliest",
                    "enable.auto.commit",false),new StringDeserializer(),new StringDeserializer())) {
                var values = new ArrayList<String>();
                consumer.subscribe(List.of("dtp.orders.v1"));
                for (int i=0;i<30 && values.size()<3;i++) {
                    consumer.poll(Duration.ofSeconds(1)).forEach(record -> {
                        assertThat(record.key()).isEqualTo("42");
                        values.add(record.value());
                    });
                }
                assertThat(values).hasSize(3);
                assertThat(values.getFirst()).isEqualTo(values.get(1));
                var event = new JsonMapper().readTree(values.getFirst());
                assertThat(event.get("eventId").asString()).isEqualTo(db.queryForObject(
                        "select id::text from domain_outbox where aggregate_sequence=1",String.class));
                assertThat(event.get("schemaVersion").asInt()).isEqualTo(1);
                assertThat(event.get("occurredAt").asString()).endsWith("Z");
                assertThat(event.get("payload").get("quantity").asString()).isEqualTo("3.0000");
                assertThat(values.getLast()).contains("ORDER_CANCELLED");
            }
            crashBoundaries(address);
        }
    }

    int published() {
        return db.queryForObject("select count(*) from domain_outbox where published_at is not null",Integer.class);
    }

    @Test
    void quarantineAndTimeout() throws Exception {
        db.execute(PLACED.replace("quantity","unexpected"));
        db.execute(CANCEL);
        var publisher = new OutboxPublisher(store,new MockEnvironment());
        publisher.poll();
        assertThat(state()).isEqualTo("QUARANTINED");
        assertThat(store.claim(5000)).isNull();
        publisher.close();

        clean();
        db.execute(PLACED);
        var future = mock(Future.class);
        when(future.get(anyLong(),any())).thenThrow(new TimeoutException())
                .thenThrow(new ExecutionException(new RecordTooLargeException("test")));
        var kafka = mock(Producer.class);
        when(kafka.send(any(ProducerRecord.class))).thenReturn(future);
        var worker = new OutboxPublisher(store,new MockEnvironment()) {
            @Override Producer<String,String> connect() { return kafka; }
        };
        try {
            worker.poll();
            assertThat(state()).isEqualTo("PENDING");
            expire();
            worker.poll();
            assertThat(state()).isEqualTo("QUARANTINED");
        } finally {
            worker.close();
        }
    }

    private void crashBoundaries(String broker) throws Exception {
        clean();
        db.execute("""
                insert into domain_outbox(producer_service,aggregate_type,aggregate_id,aggregate_sequence,event_type,payload)
                select 'order-service','TRADE',execution_id::text,1,'TRADE_EXECUTED',
                    '{"buyOrderId":"1","sellOrderId":"2","instrumentId":"1","price":"90.0000",
                      "quantity":"4.0000","totalAmount":"360.0000"}' from trades
                """);
        UUID original = db.queryForObject("select id from domain_outbox",UUID.class);
        for (String phase : List.of("BEFORE","CLAIM","SEND","ACK","COMMITTED")) {
            var child = new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                    "-XX:TieredStopAtLevel=1","-cp",System.getProperty("surefire.test.class.path"),
                    CrashPublisher.class.getName(),phase).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.INHERIT).start();
            try {
                try (var input = new DataOutputStream(child.getOutputStream())) {
                    input.writeUTF(postgres.getJdbcUrl());
                    input.writeUTF(postgres.getUsername());
                    input.writeUTF(postgres.getPassword());
                    input.writeUTF(broker);
                }
                assertThat(child.waitFor(40,TimeUnit.SECONDS)).isTrue();
                assertThat(child.exitValue()).as(phase).isEqualTo(42);
            } finally {
                child.destroyForcibly();
            }
            assertThat(db.queryForObject("select id from domain_outbox",UUID.class)).isEqualTo(original);
            assertThat(state()).isEqualTo(switch (phase) {
                case "BEFORE" -> "PENDING";
                case "COMMITTED" -> "PUBLISHED";
                default -> "SENDING";
            });
            expire();
        }
        assertThat(store.claim(5000)).isNull();
        assertThat(published()).isOne();
    }

    @Test
    void interruptedSendLeavesLeaseAndShutdownStopsClaims() throws Exception {
        db.execute(PLACED);
        var kafka = mock(Producer.class);
        var future = mock(Future.class);
        when(kafka.send(any(ProducerRecord.class))).thenReturn(future);
        when(future.get(anyLong(),any())).thenThrow(new InterruptedException());
        var publisher = new OutboxPublisher(store,new MockEnvironment()) {
            @Override Producer<String,String> connect() { return kafka; }
        };
        publisher.poll();
        assertThat(Thread.interrupted()).isTrue();
        publisher.close();
        assertThat(state()).isEqualTo("SENDING");
        expire();
        publisher.poll();
        assertThat(store.claim(5000).attempt()).isEqualTo(2);
    }
}
