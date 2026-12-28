package com.dtp.matchingengine.service;

import com.sun.net.httpserver.HttpServer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.env.MockEnvironment;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

class SettlementWorkerTest {
    private final String token = UUID.randomUUID().toString().replace("-", "").repeat(2);

    @Test
    void credentialsAndOrigins() {
        var env = new MockEnvironment();
        assertThatIllegalArgumentException().isThrownBy(() -> new SettlementWorker(null,env));
        env.setProperty("SETTLEMENT_TOKEN", token);
        env.setProperty("MATCHING_TOKEN", token);
        assertThatIllegalArgumentException().isThrownBy(() -> new SettlementWorker(null,env));
        env.setProperty("MATCHING_TOKEN", "");
        for (var url : new String[]{"file:///tmp","https://a@host","https://host?q","https://host#f",
                "https://host/api","http://example.org","ftp://localhost"}) {
            env.setProperty("ACCOUNT_SERVICE_BASE_URL",url);
            assertThatIllegalArgumentException().isThrownBy(() -> new SettlementWorker(null,env));
        }
        env.setProperty("ACCOUNT_SERVICE_BASE_URL","https://account.example.org");
        assertThatCode(() -> new SettlementWorker(null,env)).doesNotThrowAnyException();
    }

    @Test
    void surplusHistoricalPostingPausesSettlement() throws Exception {
        try (var postgres = new PostgreSQLContainer("postgres:16")) {
            postgres.start();
            var source = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
            var db = new JdbcTemplate(source);
            var migrations = Flyway.configure().dataSource(source)
                    .locations("filesystem:../user-service/src/main/resources/db/migration");
            migrations.target("9").load().migrate();
            db.execute(Files.readString(Path.of("../order-service/src/test/settlement.sql")));
            db.execute("""
                    insert into wallet_transactions(account_id,transaction_type,amount,status,reference_id,balance_after)
                    select 1,'TRADE_CREDIT',360,'COMPLETED',execution_id::text,950 from trades
                    """);
            migrations.target("10").load().migrate();
            new SettlementWorker(db,new MockEnvironment().withProperty("SETTLEMENT_TOKEN",token)).poll();
            assertThat(db.queryForObject("select retry_at is null from settlements",Boolean.class)).isTrue();
            assertThat(db.queryForObject("select count(*) from settlement_progress",Integer.class)).isZero();
            assertThat(db.queryForObject("select settlement_status from trades",String.class)).isEqualTo("PENDING");
        }
    }

    @Test
    void upgradeAndRecover() throws Exception {
        try (var postgres = new PostgreSQLContainer("postgres:16")) {
            postgres.start();
            var source = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
            var db = new JdbcTemplate(source);
            var migrations = Flyway.configure().dataSource(source)
                    .locations("filesystem:../user-service/src/main/resources/db/migration");
            migrations.target("9").load().migrate();
            db.execute(Files.readString(Path.of("../order-service/src/test/settlement.sql")));
            var id = db.queryForObject("select execution_id from trades",UUID.class);
            migrations.target("10").load().migrate();
            assertThat(db.queryForObject("select count(*) from orders where status='CANCELLED'",Integer.class)).isOne();
            assertThat(db.queryForObject("select count(*) from held_cash",Integer.class)).isEqualTo(2);
            assertThat(db.queryForObject("select count(*) from held_inventory",Integer.class)).isEqualTo(2);
            for (String sql : new String[]{
                    "delete from wallet_reservations where amount=400",
                    "update wallet_reservations set state='CONSUMED' where amount=400",
                    "update share_reservations set state='RELEASED' where quantity=4",
                    "update match_claims set buy_reference=gen_random_uuid()",
                    "update match_claims set sell_reference=gen_random_uuid()",
                    "update trades set total_amount=361",
                    "update trades set settlement_status='SETTLED',settled_at=now()"}) {
                assertThatThrownBy(() -> db.execute(sql)).isInstanceOf(DataIntegrityViolationException.class);
            }
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
            var code = new AtomicInteger(503);
            server.createContext("/internal/v1/settlements/"+id+"/CAPTURE", exchange -> {
                var body = ("\""+(code.get()==201 ? id : UUID.randomUUID())+"\"").getBytes();
                exchange.getResponseHeaders().set("Content-Type","application/json");
                exchange.sendResponseHeaders(code.get(),body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            server.start();
            try {
                var env = new MockEnvironment().withProperty("SETTLEMENT_TOKEN",token)
                        .withProperty("ACCOUNT_SERVICE_BASE_URL","http://127.0.0.1:"+server.getAddress().getPort());
                var worker = new SettlementWorker(db,env);
                db.execute("update match_claims set confirmed_at=null,retry_at=now()");
                worker.poll();
                assertThat(db.queryForObject("select count(*) from settlements",Integer.class)).isZero();
                db.execute("update match_claims set confirmed_at=now(),retry_at=null");
                // Simulate loss of the worker's database connection without touching another database.
                source.setUrl("jdbc:postgresql://127.0.0.1:1/unreachable");
                try {
                    worker.poll();
                } finally {
                    source.setUrl(postgres.getJdbcUrl());
                }
                assertThat(db.queryForObject("select count(*) from settlements",Integer.class)).isZero();
                for (int response : new int[]{503,302,409,200}) {
                    code.set(response);
                    db.execute("update settlements set retry_at=now()");
                    worker.poll();
                    assertThat(db.queryForObject("select retry_at is null from settlements",Boolean.class))
                            .isEqualTo(response==409 || response==200);
                }
                // A successful acknowledgement without a durable receipt cannot advance the economics.
                code.set(201);
                db.execute("update settlements set retry_at=now(),attempts=0");
                worker.poll();
                assertThat(db.queryForObject("select attempts from settlements",Integer.class)).isZero();
                assertThat(db.queryForObject("select next_step from settlement_progress",String.class)).isEqualTo("CAPTURE");
                db.execute("update orders set status='CANCELLED' where id=1");
                db.execute("update settlements set retry_at=now()");
                worker.poll();
                assertThat(db.queryForObject("select retry_at is null from settlements",Boolean.class)).isTrue();
                db.execute("""
                        update orders set status='MATCHED_PENDING_SETTLEMENT' where id=1;
                        insert into cash_captures(execution_id) select execution_id from settlements;
                        update wallet_reservations set state='CONSUMED' where amount=400;
                        insert into wallet_transactions(account_id,transaction_type,amount,status,reference_id,balance_after)
                        select 1,'TRADE_DEBIT',400,'COMPLETED',execution_id::text,590 from settlements;
                        insert into inventory_transfers(execution_id) select execution_id from settlements;
                        update share_reservations set state='CONSUMED' where quantity=4;
                        insert into cash_payouts(execution_id) select execution_id from settlements;
                        insert into wallet_transactions(account_id,transaction_type,amount,status,reference_id,balance_after)
                        select 2,'TRADE_CREDIT',360,'COMPLETED',execution_id::text,360 from settlements
                        union all select 1,'TRADE_REFUND',40,'COMPLETED',execution_id::text,630 from settlements;
                        insert into order_fills(execution_id) select execution_id from settlements;
                        update orders set status='FILLED',filled_quantity=quantity where id in (1,2);
                        update settlements set retry_at=now();
                        """);
                worker.poll();
                var proof = db.queryForMap("select * from trades");
                assertThatThrownBy(() -> db.execute("""
                        insert into wallet_transactions(account_id,transaction_type,amount,status,reference_id,balance_after)
                        select 1,'TRADE_CREDIT',360,'COMPLETED',execution_id::text,950 from settlements
                        """)).isInstanceOf(DataIntegrityViolationException.class);
                assertThat(proof).containsEntry("settlement_status","SETTLED").containsEntry("execution_id",id);
                assertThat(proof.get("settled_at")).isNotNull();
                migrations.target("11").load().migrate();
                assertThat(db.queryForObject("select next_step from settlement_progress",String.class)).isEqualTo("DONE");
                assertThat(db.queryForObject("select cancelled_quantity from orders where id=3",Integer.class)).isOne();
                worker.advance(new SettlementWorker.Lease(id,1));
                assertThat(db.queryForMap("select * from trades")).isEqualTo(proof);
            } finally {
                server.stop(0);
            }
        }
    }
}
