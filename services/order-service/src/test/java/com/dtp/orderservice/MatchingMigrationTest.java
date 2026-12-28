package com.dtp.orderservice;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;

class MatchingMigrationTest {
    private static Flyway migrate(DriverManagerDataSource source, String target) {
        var flyway = Flyway.configure().dataSource(source)
                .locations("filesystem:../user-service/src/main/resources/db/migration").target(target).load();
        flyway.migrate();
        assertThat(flyway.info().current().getVersion().toString()).isEqualTo(target);
        return flyway;
    }

    @Test
    void preservesAcceptedOrdersHoldsAndHistoricalTrades() {
        try (var postgres = new PostgreSQLContainer("postgres:16")) {
            postgres.start();
            var source = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
            var db = new JdbcTemplate(source);
            migrate(source, "6");
            db.execute("""
                    insert into users(first_name,email,password,status)
                        values('Buyer','b@example.org','unused','ACTIVE'),('Seller','s@example.org','unused','ACTIVE');
                    insert into accounts(user_id,account_number,account_type,status,blocked_balance)
                        values(1,'a','CASH','ACTIVE',40),(2,'b','CASH','ACTIVE',0);
                    insert into instruments(symbol,name,instrument_type,status) values('A','A','STOCK','ACTIVE');
                    insert into holdings(account_id,instrument_id,quantity,average_price,blocked_quantity)
                        values(2,1,10,8,4);
                    insert into orders(account_id,instrument_id,order_side,order_type,status,price,quantity,owner_id,reserved_amount)
                        values(1,1,'BUY','LIMIT','PENDING',10,4,1,40),(2,1,'SELL','LIMIT','PENDING',9,4,2,null),
                              (1,1,'BUY','LIMIT','FILLED',8,1,1,8),(2,1,'SELL','LIMIT','FILLED',8,1,2,null);
                    insert into trades(buy_order_id,sell_order_id,instrument_id,quantity,price,total_amount)
                        values(3,4,1,1,8,8);
                    insert into order_placements(reference,owner_id,account_id,instrument_id,request_key,quantity,price,
                                                 state,order_id,retry_at,order_side)
                        select gen_random_uuid(),owner_id,account_id,1,order_side,quantity,price,'ACCEPTED',id,now(),order_side
                        from orders where status='PENDING';
                    insert into wallet_reservations select reference,1,1,40,'HELD' from order_placements where order_id=1;
                    insert into share_reservations(reference,owner_id,account_id,instrument_id,quantity,state)
                        select reference,2,2,1,4,'HELD' from order_placements where order_id=2;
                    """);
            var placements = db.queryForList("select * from order_placements order by order_id");
            String snapshot = "select to_jsonb(o)-'claimed_quantity'-'cancelled_quantity' from orders o order by id";
            var orders = db.queryForList(snapshot);
            for (String version : new String[]{"7", "8", "9", "10", "11"}) {
                migrate(source, version).validate();
                assertThat(db.queryForList("select * from order_placements order by order_id")).isEqualTo(placements);
                assertThat(db.queryForList(snapshot)).isEqualTo(orders);
                assertThat(db.queryForObject("select count(*) from eligible_limits", Integer.class)).isEqualTo(2);
                assertThat(db.queryForObject("select amount from held_cash", Integer.class)).isEqualTo(40);
                assertThat(db.queryForObject("select quantity from held_inventory", Integer.class)).isEqualTo(4);
                assertThat(db.queryForObject("select total_amount from trades where execution_id is null", Integer.class))
                        .isEqualTo(8);
            }
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={true,false})
    void populatedPendingUpgrade(boolean confirmed) throws Exception {
        try (var postgres = new PostgreSQLContainer("postgres:16")) {
            postgres.start();
            var source = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
            var db = new JdbcTemplate(source);
            migrate(source,"10");
            db.execute(java.nio.file.Files.readString(java.nio.file.Path.of("src/test/settlement.sql")));
            if (confirmed) {
                db.execute("insert into settlements(execution_id) select execution_id from trades");
            } else {
                db.execute("update match_claims set confirmed_at=null,retry_at=now()");
                db.execute("update orders set status='MATCHING' where id in (1,2)");
            }
            var claims = db.queryForList("select * from match_claims");
            var trades = db.queryForList("select * from trades");
            migrate(source,"11").validate();
            assertThat(db.queryForList("select * from match_claims")).isEqualTo(claims);
            assertThat(db.queryForList("select * from trades")).isEqualTo(trades);
            assertThat(db.queryForObject("select count(*) from orders where claimed_quantity=4",Integer.class)).isEqualTo(2);
            assertThat(db.queryForObject("select count(*) from eligible_limits",Integer.class)).isZero();
            assertThat(db.queryForObject("select pending_capture from cash_allocation_summary",Integer.class)).isEqualTo(400);
            assertThat(db.queryForObject("select count(*) from settlement_progress where next_step='CAPTURE'",Integer.class))
                    .isEqualTo(confirmed ? 1 : 0);
        }
    }
}
