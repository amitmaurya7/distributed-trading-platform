package com.dtp.orderservice;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@Import(PostgresTestConfig.class)
@SpringBootTest(properties={"spring.flyway.enabled=true",
        "spring.flyway.locations=filesystem:../user-service/src/main/resources/db/migration"})
@AutoConfigureMockMvc(print=MockMvcPrint.NONE)
class SettlementIntegrationTest {
    static final String TOKEN = UUID.randomUUID().toString().replace("-", "").repeat(2);
    static final String API = "/internal/v1/settlements/{id}/{step}";
    @Autowired JdbcTemplate db;
    @Autowired MockMvc mvc;
    UUID id;

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry properties) {
        properties.add("SETTLEMENT_TOKEN", () -> TOKEN);
    }

    String fixture() throws Exception {
        return Files.readString(Path.of("../order-service/src/test/settlement.sql"));
    }

    @BeforeEach
    void setup() throws Exception {
        seed(fixture());
    }

    void seed(String fixture) {
        db.execute("truncate users,instruments,wallet_reservations,share_reservations cascade");
        db.execute(fixture);
        db.execute("""
                insert into settlements(execution_id) select execution_id from trades;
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
                """);
        id = db.queryForObject("select execution_id from settlements",UUID.class);
    }

    void apply(String step) throws Exception {
        mvc.perform(post(API,id,step).header("Authorization","Bearer "+TOKEN))
                .andExpect(status().isOk()).andExpect(jsonPath("$").value(id.toString()));
    }

    void reject(String step) throws Exception {
        mvc.perform(post(API,id,step).header("Authorization","Bearer "+TOKEN))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.status").value(409));
    }

    void check(String sql, int expected) {
        assertThat(db.queryForObject(sql,Integer.class)).isEqualTo(expected);
    }

    @Test
    void pausedExecutionCannotAdvanceWithServiceCredential() throws Exception {
        db.update("update settlements set retry_at=null");
        reject("FILL");
        check("select count(*) from settlement_progress where next_step='FILL'",1);
    }

    @Test
    void onlyTrustedBodylessCommands() throws Exception {
        var step = "FILL";
        mvc.perform(post(API,id,step)).andExpect(status().isUnauthorized());
        mvc.perform(post(API,id,step).header("Authorization","Bearer invalid")).andExpect(status().isUnauthorized());
        mvc.perform(post(API,id,step).header("Authorization","Bearer "+TOKEN).content("{\"amount\":1}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post(API,id,step).header("Authorization","Bearer "+TOKEN).queryParam("reference","other"))
                .andExpect(status().isBadRequest());
        mvc.perform(post(API,UUID.randomUUID(),step).header("Authorization","Bearer "+TOKEN))
                .andExpect(status().isConflict());
    }

    @Test
    void fillsOnceThenConfirmsOriginalMatch() throws Exception {
        apply("FILL");
        apply("FILL");
        book.confirm(id);
        check("select count(*) from orders where filled_quantity=4 and status='FILLED' and version=1",2);
        check("select count(*) from trades where settlement_status='PENDING'",1);
    }

    @Autowired com.dtp.orderservice.service.MatchBook book;

    @Test
    void mismatchedPriceBlocksBothFills() throws Exception {
        db.update("update orders set price=91 where id=2");
        reject("FILL");
        check("select count(*) from orders where version=0",3);
    }

    @Test
    void unsupportedCommandsCannotAdvance(@Autowired com.dtp.orderservice.service.SettlementService service) throws Exception {
        mvc.perform(post(API,id,"FILL").header("Authorization","Bearer "+TOKEN)
                .header("Transfer-Encoding","chunked")).andExpect(status().isBadRequest());
        org.assertj.core.api.Assertions.assertThatIllegalArgumentException().isThrownBy(() -> service.apply(id,"RELEASE"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"orders when (old.id=2)"})
    void skippedWriteRollsBackEntireStep(String target) throws Exception {
        // Simulate a write returning zero affected rows after a previous mutation.
        String table = target.split(" ")[0];
        String condition = target.substring(table.length());
        String action = table.equals("wallet_transactions") ? "insert" : "update";
        db.execute("create or replace function skip_change() returns trigger language plpgsql as $$ begin return null; end $$");
        db.execute("create trigger skip_change before "+action+" on "+table+" for each row"+condition+" execute function skip_change()");
        try {
            reject("FILL");
            check("select count(*) from settlement_progress where next_step='FILL'",1);
            check("select sum(version) from orders",0);
        } finally {
            db.execute("drop trigger skip_change on "+table);
        }
    }
}
