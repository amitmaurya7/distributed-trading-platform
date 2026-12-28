package com.dtp.accountservice;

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
        reject("CAPTURE");
        check("select count(*) from settlement_progress where next_step='CAPTURE'",1);
    }

    @Test
    void onlyTrustedBodylessCommands() throws Exception {
        var step = "CAPTURE";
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
    void depositCannotCrowdOutPendingCredit(@Autowired com.dtp.accountservice.service.WalletService wallet) throws Exception {
        apply("CAPTURE");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> wallet.apply(2,2,
                com.dtp.accountservice.enums.TransactionType.DEPOSIT,"test",new java.math.BigDecimal("999999999999999")))
                .isInstanceOf(com.dtp.accountservice.exception.WalletConflictException.class);
    }

    @Test
    void reconcileAndReplay() throws Exception {
        apply("CAPTURE");
        apply("CAPTURE");
        check("select count(*) from accounts where blocked_balance=10 and available_balance=590",1);
        check("select seller_due+buyer_due from settlement_clearing",400);
        reject("PAYOUT");
        transfer();
        apply("PAYOUT");
        apply("PAYOUT");
        check("select seller_due+buyer_due from settlement_clearing",0);
        check("select available_balance from accounts where id=1",630);
        check("select available_balance from accounts where id=2",360);
        check("select count(*) from wallet_transactions",4);
        check("select sum(incoming_settlement) from accounts",0);
    }

    private void transfer() {
        db.execute("""
                insert into inventory_transfers(execution_id) select execution_id from settlements;
                update share_reservations set state='CONSUMED' where quantity=4;
                """);
    }

    @Test
    void rollbackOnCapacityOrLedgerConflict() throws Exception {
        db.update("update accounts set available_balance=999999999999999 where id=2");
        reject("CAPTURE");
        check("select blocked_balance from accounts where id=1",410);
        check("select count(*) from cash_captures",0);
        db.update("update accounts set available_balance=0 where id=2");
        db.update("update wallet_transactions set amount=399");
        reject("CAPTURE");
        check("select count(*) from cash_captures",0);
    }

    @Test
    void equalLimitsNeedNoRefundEntry() throws Exception {
        seed(fixture().replace("100,4,1,400","90,4,1,360").replace("400","360").replace("410","370"));
        apply("CAPTURE");
        transfer();
        apply("PAYOUT");
        check("select count(*) from wallet_transactions where transaction_type='TRADE_REFUND'",0);
        check("select available_balance from accounts where id=2",360);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={
            "update wallet_reservations set account_id=2 where amount=400",
            "update accounts set blocked_balance=409 where id=1",
            "update wallet_reservations set amount=401 where amount=400",
            "update orders set status='CANCELLED' where id=1",
            "update orders set status='CANCELLING' where id=2",
            "update match_claims set confirmed_at=null,retry_at=now()",
            "update orders set account_id=2 where id=1"})
    void rejectsInvalidProof(String sql) throws Exception {
        db.execute(sql);
        reject("CAPTURE");
        check("select count(*) from cash_captures",0);
    }

    @Test
    void unsupportedCommandsCannotAdvance(@Autowired com.dtp.accountservice.service.SettlementService service) throws Exception {
        mvc.perform(post(API,id,"CAPTURE").header("Authorization","Bearer "+TOKEN)
                .header("Transfer-Encoding","chunked")).andExpect(status().isBadRequest());
        org.assertj.core.api.Assertions.assertThatIllegalArgumentException().isThrownBy(() -> service.apply(id,"RELEASE"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"accounts when (old.id=2)","wallet_reservations","wallet_transactions"})
    void skippedWriteRollsBackEntireStep(String target) throws Exception {
        // Simulate a write returning zero affected rows after a previous mutation.
        String table = target.split(" ")[0];
        String condition = target.substring(table.length());
        String action = table.equals("wallet_transactions") ? "insert" : "update";
        db.execute("create or replace function skip_change() returns trigger language plpgsql as $$ begin return null; end $$");
        db.execute("create trigger skip_change before "+action+" on "+table+" for each row"+condition+" execute function skip_change()");
        try {
            reject("CAPTURE");
            check("select count(*) from settlement_progress where next_step='CAPTURE'",1);
            check("select sum(version) from accounts",0);
        } finally {
            db.execute("drop trigger skip_change on "+table);
        }
    }

    @Autowired com.dtp.accountservice.service.ReservationService reservations;

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={true,false})
    void cancelResidualBeforeOrAfterCapture(boolean first) throws Exception {
        seed(fixture().replace("100,4,1,400","100,10,1,1000").replace("400","1000").replace("410","1010"));
        var ref = db.queryForObject("select buy_reference from match_claims",UUID.class);
        var cmd = new com.dtp.accountservice.service.ReservationService.Command(1,1,new java.math.BigDecimal("600"));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> reservations.releaseAccepted(ref,cmd))
                .isInstanceOf(com.dtp.accountservice.exception.WalletConflictException.class);
        if (!first) apply("CAPTURE");
        db.update("update orders set status='CANCELLING' where id=1");
        db.update("update accounts set blocked_balance=blocked_balance-1 where id=1");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> reservations.releaseAccepted(ref,cmd))
                .isInstanceOf(com.dtp.accountservice.exception.WalletConflictException.class);
        db.update("update accounts set blocked_balance=blocked_balance+1 where id=1");
        var proof = reservations.releaseAccepted(ref,cmd);
        assertThat(reservations.releaseAccepted(ref,cmd)).isEqualTo(proof);
        check("select blocked_balance from accounts where id=1",first ? 410 : 10);
        if (first) apply("CAPTURE");
        apply("CAPTURE");
        transfer();
        apply("PAYOUT");
        check("select blocked_balance from accounts where id=1",10);
        check("select available_balance from accounts where id=1",1230);
        check("select available_balance from accounts where id=2",360);
        check("select count(*) from wallet_transactions where transaction_type='ORDER_RELEASE' and amount=600",1);
        check("select count(*) from cash_backing where outstanding=0 and state='CONSUMED'",1);
    }
}
