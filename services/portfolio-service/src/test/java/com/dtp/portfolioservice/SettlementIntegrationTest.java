package com.dtp.portfolioservice;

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
        reject("TRANSFER");
        check("select count(*) from settlement_progress where next_step='TRANSFER'",1);
    }

    @Test
    void onlyTrustedBodylessCommands() throws Exception {
        var step = "TRANSFER";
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
    void createAndReplay() throws Exception {
        apply("TRANSFER");
        apply("TRANSFER");
        check("select count(*) from holdings where account_id=2 and quantity=6 and blocked_quantity=1 and average_price=42",1);
        check("select count(*) from holdings where account_id=1 and quantity=4 and average_price=90",1);
        check("select sum(quantity) from holdings",10);
    }

    @Test
    void weightedAverageAndLastShare() throws Exception {
        db.update("insert into holdings(account_id,instrument_id,quantity,average_price,blocked_quantity) values(1,1,3,70,1)");
        db.update("delete from share_reservations where quantity=1");
        db.update("update holdings set quantity=4,blocked_quantity=4 where account_id=2");
        apply("TRANSFER");
        check("select count(*) from holdings where account_id=1 and quantity=7 and average_price=81.4286 and blocked_quantity=1",1);
        check("select count(*) from holdings where account_id=2 and quantity=0 and average_price=0 and blocked_quantity=0",1);
    }

    @Test
    void overflowRollsBackSeller() throws Exception {
        db.update("insert into holdings(account_id,instrument_id,quantity) values(1,1,999999999999999)");
        reject("TRANSFER");
        check("select quantity from holdings where account_id=2",10);
        check("select count(*) from inventory_transfers",0);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={
            "update share_reservations set instrument_id=2 where quantity=4",
            "update holdings set blocked_quantity=3",
            "update orders set account_id=2 where id=1"})
    void rejectsInvalidProof(String sql) throws Exception {
        db.execute(sql);
        reject("TRANSFER");
        check("select count(*) from inventory_transfers",0);
    }

    @Test
    void unsupportedCommandsCannotAdvance(@Autowired com.dtp.portfolioservice.service.SettlementService service) throws Exception {
        mvc.perform(post(API,id,"TRANSFER").header("Authorization","Bearer "+TOKEN)
                .header("Transfer-Encoding","chunked")).andExpect(status().isBadRequest());
        org.assertj.core.api.Assertions.assertThatIllegalArgumentException().isThrownBy(() -> service.apply(id,"RELEASE"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"holdings when (old.account_id=1)","share_reservations"})
    void skippedWriteRollsBackEntireStep(String target) throws Exception {
        // Simulate a write returning zero affected rows after a previous mutation.
        String table = target.split(" ")[0];
        String condition = target.substring(table.length());
        String action = table.equals("wallet_transactions") ? "insert" : "update";
        db.execute("create or replace function skip_change() returns trigger language plpgsql as $$ begin return null; end $$");
        db.execute("create trigger skip_change before "+action+" on "+table+" for each row"+condition+" execute function skip_change()");
        try {
            reject("TRANSFER");
            check("select count(*) from settlement_progress where next_step='TRANSFER'",1);
            check("select sum(version) from holdings",0);
        } finally {
            db.execute("drop trigger skip_change on "+table);
        }
    }

    @Autowired com.dtp.portfolioservice.service.ShareReservations reservations;

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={true,false})
    void cancelResidualBeforeOrAfterTransfer(boolean first) throws Exception {
        seed(fixture().replace("90,4,2,null","90,9,2,null").replace("2,2,1,4,'HELD'","2,2,1,9,'HELD'")
                .replace("10,42,5","10,42,10"));
        var ref = db.queryForObject("select sell_reference from match_claims",UUID.class);
        var cmd = new com.dtp.portfolioservice.service.ShareReservations.Command(2,2,1,new java.math.BigDecimal("5"));
        var cancel = new com.dtp.portfolioservice.service.ShareReservations.Cancellation(2,cmd);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> reservations.cancel(ref,cancel))
                .isInstanceOf(com.dtp.portfolioservice.service.ShareReservations.ReferenceConflict.class);
        if (!first) apply("TRANSFER");
        db.update("update orders set status='CANCELLING' where id=2");
        db.update("update holdings set blocked_quantity=blocked_quantity-1 where account_id=2");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> reservations.cancel(ref,cancel))
                .isInstanceOf(com.dtp.portfolioservice.service.ShareReservations.ReferenceConflict.class);
        db.update("update holdings set blocked_quantity=blocked_quantity+1 where account_id=2");
        var proof = reservations.cancel(ref,cancel);
        assertThat(reservations.cancel(ref,cancel)).isEqualTo(proof);
        check("select blocked_quantity from holdings where account_id=2",first ? 5 : 1);
        if (first) apply("TRANSFER");
        apply("TRANSFER");
        check("select sum(quantity) from holdings",10);
        check("select count(*) from holdings where account_id=2 and quantity=6 and average_price=42 and blocked_quantity=1",1);
        check("select units from residual_releases",5);
        check("select count(*) from inventory_backing where outstanding=0 and state='CONSUMED'",1);
    }
}
