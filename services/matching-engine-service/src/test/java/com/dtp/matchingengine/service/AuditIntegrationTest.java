package com.dtp.matchingengine.service;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.admin.*;
import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.clients.producer.*;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.testcontainers.kafka.ConfluentKafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.io.DataOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

import static com.dtp.matchingengine.service.AuditEventTest.*;
import static com.dtp.matchingengine.service.AuditStore.Outcome.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AuditIntegrationTest {
    static final String ORDER_DLQ = "dtp.orders.dlq.v1", TRADE_DLQ = "dtp.trades.dlq.v1";
    static final String GROUP = "dtp.trading-audit.v1";
    static final TopicPartition OP = new TopicPartition(ORDERS,0), TP = new TopicPartition(TRADES,0);
    final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16");
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    final MockEnvironment env = new MockEnvironment().withProperty("AUDIT_SECURITY_PROTOCOL","PLAINTEXT")
            .withProperty("AUDIT_POLL_MS","100").withProperty("AUDIT_BACKOFF_MS","500")
            .withProperty("AUDIT_ATTEMPTS","2").withProperty("AUDIT_MAX_POLL_RECORDS","3");
    DriverManagerDataSource source;
    AnnotationConfigApplicationContext context;
    AuditStore store;
    JdbcTemplate db;
    List<String> before;

    @EnableTransactionManagement
    static class Transactions {}

    static AnnotationConfigApplicationContext context(DriverManagerDataSource source) {
        var application = new AnnotationConfigApplicationContext();
        application.register(Transactions.class,AuditStore.class);
        application.registerBean(JdbcTemplate.class, () -> new JdbcTemplate(source));
        application.registerBean(DataSourceTransactionManager.class, () -> new DataSourceTransactionManager(source));
        application.refresh();
        return application;
    }

    List<String> snapshot() {
        return List.of("accounts","wallet_transactions","wallet_reservations","share_reservations","holdings",
                "orders","trades","settlements","cash_captures","inventory_transfers","cash_payouts",
                "order_fills","domain_outbox").stream().map(table -> db.queryForObject(
                "select coalesce(jsonb_agg(to_jsonb(t) order by to_jsonb(t))::text,'[]') from "+table+" t",
                String.class)).toList();
    }

    @BeforeAll
    void upgrade() throws Exception {
        postgres.start();
        source = new DriverManagerDataSource(postgres.getJdbcUrl(),postgres.getUsername(),postgres.getPassword());
        context = context(source);
        store = context.getBean(AuditStore.class);
        db = context.getBean(JdbcTemplate.class);
        var migration = Flyway.configure().dataSource(source)
                .locations("filesystem:../user-service/src/main/resources/db/migration");
        migration.target("12").load().migrate();
        db.execute(Files.readString(Path.of("../order-service/src/test/settlement.sql")));
        db.execute(OutboxTest.PLACED);
        db.execute("insert into settlements(execution_id) select execution_id from trades");
        before = snapshot();
        migration.target("13").load().migrate();
        assertThat(snapshot()).isEqualTo(before);
        assertThat(db.queryForObject("select count(*) from audit_inbox",Integer.class)).isZero();
    }

    @AfterAll
    void stop() {
        try (var container = postgres; var application = context) {
            assertThat(snapshot()).isEqualTo(before);
        }
    }

    int count(String group) {
        return db.queryForObject("select count(*) from trading_event_audit where consumer_name=?",Integer.class,group);
    }

    @Test
    void concurrentAtomicEffectsAndRollback() throws Exception {
        var original = record(ORDERS,"42",ORDER,1);
        var event = parse(original);
        db.execute("""
                create function suppress_projection() returns trigger language plpgsql as $$
                begin return null; end $$;
                create trigger suppress before insert on trading_event_audit
                for each row when (new.consumer_name='rollback') execute function suppress_projection()
                """);
        try {
            assertThatThrownBy(() -> store.append("rollback",event,original)).isInstanceOf(IllegalStateException.class);
            assertThat(db.queryForObject("select count(*) from audit_inbox where consumer_name='rollback'",
                    Integer.class)).isZero();
        } finally {
            db.execute("drop trigger suppress on trading_event_audit");
        }
        try (var pool = Executors.newFixedThreadPool(2)) {
            var gate = new CyclicBarrier(2);
            Callable<AuditStore.Outcome> task = () -> {
                gate.await(5,SECONDS);
                return store.append("race",event,original);
            };
            var a = pool.submit(task);
            var b = pool.submit(task);
            assertThat(List.of(a.get(10,SECONDS),b.get(10,SECONDS))).containsExactlyInAnyOrder(PROCESSED,DUPLICATE);
        }
        var reordered = record(ORDERS,"42",ORDER.replace(
                "\"instrumentId\":\"1\",\"side\":\"BUY\"","\"side\":\"BUY\",\"instrumentId\":\"1\""),9);
        assertThat(store.append("race",parse(reordered),reordered)).isEqualTo(DUPLICATE);
        var changed = record(ORDERS,"42",ORDER.replace("3.0000","4.0000"),11);
        assertThat(store.append("race",parse(changed),changed)).isEqualTo(CONFLICT);
        var cancel = record(ORDERS,"42",cancellation(),12);
        assertThat(store.append("race",parse(cancel),cancel)).isEqualTo(PROCESSED);
        assertThat(store.append("race",event,original)).isEqualTo(DUPLICATE);
        assertThat(count("race")).isEqualTo(2);
        assertThat(store.append("history",parse(cancel),cancel)).isEqualTo(PROCESSED);
        assertThat(count("history")).isOne();
        for (int i=0;i<2;i++) {
            var execution = UUID.randomUUID();
            var trade = record(TRADES,execution.toString(),trade(execution,true),i);
            assertThat(store.append("trades",parse(trade),trade)).isEqualTo(PROCESSED);
        }
        assertThat(count("trades")).isEqualTo(2);
        assertThatThrownBy(() -> db.update("delete from audit_inbox where consumer_name='race'"))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    }

    @Test
    void realBroker() throws Exception {
        try (var broker = new ConfluentKafkaContainer("confluentinc/cp-kafka:7.6.1")) {
            broker.start();
            var address = broker.getBootstrapServers();
            env.setProperty("KAFKA_BOOTSTRAP_SERVERS",address);
            var config = Map.<String,Object>of("bootstrap.servers",address);
            try (var admin = Admin.create(config);
                 var writer = new KafkaProducer<>(config,new StringSerializer(),new StringSerializer())) {
                admin.createTopics(List.of(ORDERS,TRADES,ORDER_DLQ,TRADE_DLQ).stream()
                        .map(name -> new NewTopic(name,1,(short)1)).toList()).all().get(20,SECONDS);
                send(writer,ORDERS,"42",ORDER);
                crash(address,"DB");
                assertThat(count(GROUP)).isOne();
                assertThat(offset(admin,OP)).isZero();
                var worker = new AuditConsumer(store,meters,env);
                try {
                    worker.start();
                    committed(admin,OP,1);
                    assertThat(metric("DUPLICATE")).isPositive();
                } finally {
                    worker.close();
                }
                send(writer,ORDERS,"private-key","broken-message");
                crash(address,"DLQ");
                assertThat(offset(admin,OP)).isOne();
                verifyHandoff(broker,writer,admin,address);
                replayAndRebalance(writer,admin);
                assertThat(snapshot()).isEqualTo(before);
            }
        }
    }

    private void crash(String broker,String phase) throws Exception {
        var child = new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                "-XX:TieredStopAtLevel=1","-cp",System.getProperty("surefire.test.class.path"),
                CrashAudit.class.getName(),phase).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try {
            try (var input = new DataOutputStream(child.getOutputStream())) {
                input.writeUTF(postgres.getJdbcUrl());
                input.writeUTF(postgres.getUsername());
                input.writeUTF(postgres.getPassword());
                input.writeUTF(broker);
            }
            assertThat(child.waitFor(40,SECONDS)).isTrue();
            assertThat(child.exitValue()).as(phase).isEqualTo(42);
        } finally {
            child.destroyForcibly();
        }
    }

    static KafkaConsumer<byte[],byte[]> reader(String address) {
        return new KafkaConsumer<>(Map.of("bootstrap.servers",address,"group.id",GROUP,
                "enable.auto.commit",false,"auto.offset.reset","earliest"),
                new ByteArrayDeserializer(),new ByteArrayDeserializer());
    }

    static void send(Producer<String,String> writer,String topic,String key,String value) throws Exception {
        writer.send(new ProducerRecord<>(topic,key,value)).get(15,SECONDS);
    }

    double metric(String tag) {
        return meters.counter("audit.records","outcome",tag).count();
    }

    long offset(Admin admin,TopicPartition tp) throws Exception {
        return admin.listConsumerGroupOffsets(GROUP).partitionsToOffsetAndMetadata().get(10,SECONDS)
                .getOrDefault(tp,new OffsetAndMetadata(0)).offset();
    }

    void committed(Admin admin,TopicPartition tp,long expected) {
        await().atMost(45,SECONDS).until(() -> offset(admin,tp)==expected);
    }

    void verifyHandoff(ConfluentKafkaContainer broker, Producer<String,String> writer, Admin admin,
                       String address) throws Exception {
        var app = new AuditConsumer(store,meters,env);
        try (var client = reader(address);
             var dlq = new KafkaProducer<>(Map.of("bootstrap.servers",address,"acks","all","max.block.ms",1500,
                     "delivery.timeout.ms",2000,"request.timeout.ms",1000),new StringSerializer(),new StringSerializer())) {
            client.assign(List.of(OP));
            var loop = app.new Loop(client,dlq);
            var pending = new ArrayList<ConsumerRecord<byte[],byte[]>>();
            await().atMost(15,SECONDS).until(() -> {
                client.poll(Duration.ofMillis(300)).forEach(pending::add);
                return !pending.isEmpty();
            });
            // Pause only the disposable broker JVM. Rootless Docker may lack a cgroup freezer.
            String pid = broker.execInContainer("sh","-c",
                    "for p in /proc/[0-9]*; do if grep -qx java $p/comm; then basename $p; fi; done")
                    .getStdout().trim();
            assertThat(pid).matches("[0-9]+");
            assertThat(broker.execInContainer("sh","-c","kill -STOP "+pid).getExitCode()).isZero();
            try {
                assertThat(loop.handle(OP,pending.getFirst())).isFalse();
                assertThat(client.paused()).contains(OP);
            } finally {
                assertThat(broker.execInContainer("sh","-c","kill -CONT "+pid).getExitCode()).isZero();
            }
            assertThat(offset(admin,OP)).isOne();
            assertThat(metric("dlq_failure")).isOne();
            // Revocation while paused drops volatile delay state only.
            loop.onPartitionsRevoked(List.of(OP));
            assertThat(metric("revoked")).isPositive();
        }
        send(writer,ORDERS,"42",ORDER.replace("3.0000","5.0000"));
        send(writer,ORDERS,"42",ORDER.replace("Version\":1","Version\":2"));
        send(writer,ORDERS,"42",cancellation());
        send(writer,ORDERS,"42",ORDER);
        try {
            app.start();
            committed(admin,OP,6);
            assertThat(count(GROUP)).isEqualTo(2);
            assertThat(metric("CONFLICT")).isOne();
        } finally {
            app.close();
        }
        var failures = readFailures(address,ORDER_DLQ,4);
        assertThat(failures.get(0).key()).isEqualTo(failures.get(1).key());
        assertThat(failures.get(2).value()).contains("CONFLICT");
        assertThat(failures.get(3).value()).contains("INVALID","30237fbc");
        for (var failure : failures) {
            assertThat(failure.value()).contains("valueSha256","keySha256","sourceOffset","failureId")
                    .doesNotContain("broken-message","private-key","Exception");
        }
    }

    List<ConsumerRecord<String,String>> readFailures(String broker,String topic,int count) {
        try (var reader = new KafkaConsumer<>(Map.of("bootstrap.servers",broker,"enable.auto.commit",false),
                new StringDeserializer(),new StringDeserializer())) {
            var partition = new TopicPartition(topic,0);
            reader.assign(List.of(partition));
            reader.seekToBeginning(List.of(partition));
            var records = new ArrayList<ConsumerRecord<String,String>>();
            await().atMost(15,SECONDS).until(() -> {
                reader.poll(Duration.ofMillis(200)).forEach(records::add);
                return records.size()>=count;
            });
            return records;
        }
    }

    void replayAndRebalance(Producer<String,String> writer, Admin admin) throws Exception {
        var first = new AuditConsumer(store,meters,env);
        var second = new AuditConsumer(store,new SimpleMeterRegistry(),env);
        String address = env.getRequiredProperty("KAFKA_BOOTSTRAP_SERVERS");
        var id = UUID.randomUUID();
        String original = trade(id,true);
        try {
            source.setUrl("jdbc:postgresql://127.0.0.1:1/unavailable");
            first.start();
            send(writer,TRADES,id.toString(),original);
            committed(admin,TP,1);
            assertThat(metric("retry")).isPositive();
            assertThat(metric("exhausted")).isOne();
            var failed = readFailures(address,TRADE_DLQ,1).getFirst();
            assertThat(failed.value()).contains("EXHAUSTED","\"attempts\":2");
            source.setUrl(postgres.getJdbcUrl());
            // Recover the exact original from its source coordinates. Replay twice.
            try (var replay = reader(address)) {
                replay.assign(List.of(TP));
                replay.seek(TP,0);
                var records = new ArrayList<ConsumerRecord<byte[],byte[]>>();
                await().atMost(10,SECONDS).until(() -> {
                    replay.poll(Duration.ofMillis(200)).forEach(records::add);
                    return !records.isEmpty();
                });
                var item = records.getFirst();
                assertThat(failed.value()).contains(HexFormat.of().formatHex(
                        java.security.MessageDigest.getInstance("SHA-256").digest(item.value())));
                for (int i=0;i<2;i++)
                    send(writer,TRADES,new String(item.key(),UTF_8),new String(item.value(),UTF_8));
            }
            committed(admin,TP,3);
            assertThat(count(GROUP)).isEqualTo(3);

            // Hold a real transaction open while the second instance joins.
            try (var lock = source.getConnection()) {
                lock.setAutoCommit(false);
                lock.createStatement().execute("lock table trading_event_audit in access exclusive mode");
                var execution = UUID.randomUUID();
                send(writer,TRADES,execution.toString(),trade(execution,false));
                await().atMost(4,SECONDS).until(() -> db.queryForObject("""
                        select exists(select from pg_locks where relation='trading_event_audit'::regclass
                        and not granted)
                        """,Boolean.class));
                second.start();
                await().atMost(4,SECONDS).until(() -> admin.describeConsumerGroups(List.of(GROUP))
                        .all().get(3,SECONDS).get(GROUP).groupState().name().contains("REBALANC"));
                lock.commit();
            }
            committed(admin,TP,4);
            assertThat(count(GROUP)).isEqualTo(4);
            await().atMost(10,SECONDS).until(() -> metric("assigned")>=2);
        } finally {
            source.setUrl(postgres.getJdbcUrl());
            first.close();
            second.close();
        }
    }
}
