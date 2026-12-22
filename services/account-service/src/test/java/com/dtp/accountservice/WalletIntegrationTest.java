package com.dtp.accountservice;

import com.dtp.accountservice.entity.Account;
import com.dtp.accountservice.enums.AccountType;
import com.dtp.accountservice.repository.AccountRepository;
import com.dtp.accountservice.security.UserIdentityClient;
import com.dtp.accountservice.service.WalletService;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;

import static com.dtp.accountservice.enums.TransactionType.DEPOSIT;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.flyway.locations=filesystem:../user-service/src/main/resources/db/migration"
})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@Import(PostgresTestConfig.class)
@ExtendWith(OutputCaptureExtension.class)
class WalletIntegrationTest {
    private static final String TOKEN = UUID.randomUUID().toString();
    @Autowired MockMvc mvc;
    @Autowired AccountRepository accounts;
    @Autowired JdbcTemplate jdbc;
    @Autowired WalletService wallet;
    @Autowired TransactionTemplate tx;
    @MockitoBean UserIdentityClient identities;
    private long id;
    private String base;

    @BeforeAll
    static void seed(@Autowired JdbcTemplate jdbc) {
        jdbc.update("""
                INSERT INTO users (id,first_name,email,password,status)
                VALUES (7,'Owner','wallet@example.org','unused','ACTIVE')
                """);
    }

    @BeforeEach
    void setup() {
        when(identities.verify(TOKEN)).thenReturn(7L);
        when(identities.verify("other")).thenReturn(8L);
        Account account = new Account(7L, UUID.randomUUID().toString(), AccountType.CASH);
        account.setBlockedBalance(new BigDecimal("50"));
        id = accounts.saveAndFlush(account).getId();
        base = "/api/v1/accounts/" + id;
    }

    private ResultActions send(String op, String key, String amount) throws Exception {
        return mvc.perform(post(base + "/" + op).header("Authorization", "Bearer " + TOKEN)
                .header("Idempotency-Key", key).contentType("application/json")
                .content("{\"amount\":" + amount + "}"));
    }

    private ResultActions history(String query) throws Exception {
        return mvc.perform(get(base + "/transactions" + query).header("Authorization", "Bearer " + TOKEN));
    }

    private void persisted(String balance, int count) {
        Account actual = accounts.findById(id).orElseThrow();
        assertThat(actual.getAvailableBalance()).isEqualByComparingTo(balance);
        assertThat(actual.getBlockedBalance()).isEqualByComparingTo("50");
        assertThat(actual.getVersion()).isEqualTo((long) count);
        assertThat(jdbc.queryForList("select status from wallet_transactions where account_id=?", String.class, id))
                .hasSize(count).allMatch("COMPLETED"::equals);
    }

    @Test
    void retriesReturnOriginalSnapshotsAcrossTransactions(CapturedOutput logs) throws Exception {
        history("").andExpect(content().json("[]"));
        String credit = send("deposit", "same", "10.1234").andExpect(status().isCreated())
                .andExpect(jsonPath("$.type").value("DEPOSIT"))
                .andExpect(jsonPath("$.balanceAfter").value(10.1234))
                .andExpect(jsonPath("$.referenceId").value("same"))
                .andExpect(jsonPath("$.createdAt").isNotEmpty())
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andReturn().getResponse().getContentAsString();
        assertThat(credit).doesNotContain(TOKEN, "password", "userId", "accountNumber", "blockedBalance");
        String debit = send("withdraw", "same", "5").andExpect(status().isCreated())
                .andExpect(jsonPath("$.type").value("WITHDRAWAL"))
                .andReturn().getResponse().getContentAsString();
        send("deposit", "second", "1").andExpect(status().isCreated());
        send("deposit", "same", "10.1234").andExpect(status().isOk()).andExpect(content().string(credit));
        send("withdraw", "same", "5.0000").andExpect(status().isOk()).andExpect(content().string(debit));
        send("withdraw", "same", "4").andExpect(status().isConflict());
        persisted("6.1234", 3);
        assertThat(logs.getAll()).doesNotContain(TOKEN);
    }

    @Test
    void rejectedAttemptsDoNotConsumeKeysOrUseBlockedFunds() throws Exception {
        send("withdraw", "retry", "10").andExpect(status().isConflict());
        persisted("0", 0);
        send("deposit", "fund", "15").andExpect(status().isCreated());
        send("withdraw", "retry", "10").andExpect(status().isCreated());
        send("withdraw", "rest", "5").andExpect(status().isCreated());
        send("withdraw", "extra", "0.0001").andExpect(status().isConflict());
        persisted("0", 3);
    }

    @Test
    void maximumAmountIsExactAndOverflowRollsBack() throws Exception {
        String max = "999999999999999.9999";
        String json = send("deposit", "max", max).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        assertThat(json).contains("\"balanceAfter\":" + max, "\"amount\":" + max);
        send("deposit", "overflow", "0.0001").andExpect(status().isConflict());
        persisted(max, 1);
    }

    @Test
    void paginationBreaksTimestampTiesAndIsolatesAccounts() throws Exception {
        send("deposit", "first", "1").andExpect(status().isCreated());
        send("deposit", "second", "2").andExpect(status().isCreated());
        jdbc.update("update wallet_transactions set created_at=current_timestamp where account_id=?", id);
        long another = accounts.saveAndFlush(new Account(7L, UUID.randomUUID().toString(), AccountType.CASH)).getId();
        wallet.apply(7, another, DEPOSIT, "second", BigDecimal.TEN);
        history("?size=1").andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].referenceId").value("second"));
        history("?page=1&size=1").andExpect(jsonPath("$[0].referenceId").value("first"));
        history("?page=2&size=1").andExpect(content().json("[]"));
    }

    @Test
    void foreignAndMissingAccountsAreIndistinguishable() throws Exception {
        for (String path : List.of(base, "/api/v1/accounts/999999")) {
            mvc.perform(get(path + "/transactions?userId=7").header("Authorization", "Bearer other"))
                    .andExpect(status().isNotFound()).andExpect(jsonPath("$.detail").value("Account not found."));
            mvc.perform(post(path + "/deposit?userId=7").header("Authorization", "Bearer other")
                    .header("Idempotency-Key", "key").contentType("application/json").content("{\"amount\":1}"))
                    .andExpect(status().isNotFound());
        }
        persisted("0", 0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"BLOCKED", "SUSPENDED", "CLOSED", "MARGIN"})
    void stateCheckedEvenOnReplay(String state) throws Exception {
        send("deposit", "initial", "10").andExpect(status().isCreated());
        if ("MARGIN".equals(state)) {
            jdbc.update("update accounts set account_type='MARGIN' where id=?", id);
        } else {
            jdbc.update("update accounts set status=? where id=?", state, id);
        }
        send("deposit", "initial", "10").andExpect(status().isConflict());
        send("withdraw", "attempt", "1").andExpect(status().isConflict());
        history("").andExpect(status().isConflict());
        persisted("10", 1);
    }

    private List<Integer> race(Callable<Integer> first, Callable<Integer> second) throws Exception {
        var gate = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var left = pool.submit(() -> {
                gate.await(5, SECONDS);
                return first.call();
            });
            var right = pool.submit(() -> {
                gate.await(5, SECONDS);
                return second.call();
            });
            return List.of(left.get(15, SECONDS), right.get(15, SECONDS));
        }
    }

    private Callable<Integer> request(String op, String key, String amount) {
        return () -> send(op, key, amount).andReturn().getResponse().getStatus();
    }

    @Test
    void competingWithdrawalsCannotOverdraw() throws Exception {
        send("deposit", "start", "1000").andExpect(status().isCreated());
        assertThat(race(request("withdraw", "a", "800"), request("withdraw", "b", "800")))
                .containsExactlyInAnyOrder(201, 409);
        persisted("200", 2);
    }

    @Test
    void sameKeyAppliesOnceForBothOperations() throws Exception {
        var credit = request("deposit", "same", "10");
        assertThat(race(credit, credit)).containsExactlyInAnyOrder(200, 201);
        var debit = request("withdraw", "same", "8");
        assertThat(race(debit, debit)).containsExactlyInAnyOrder(200, 201);
        persisted("2", 2);
    }

    @Test
    void concurrentDifferentAmountsWithOneKeyCommitOnlyTheWinner() throws Exception {
        var statuses = race(request("deposit", "shared", "1"), request("deposit", "shared", "2"));
        assertThat(statuses).containsExactlyInAnyOrder(201, 409);
        persisted(statuses.getFirst() == 201 ? "1" : "2", 1);
    }

    @Test
    void concurrentCreditsAndMixedOperationsPreserveUpdates() throws Exception {
        assertThat(race(request("deposit", "a", "20"), request("deposit", "b", "10")))
                .containsExactly(201, 201);
        persisted("30", 2);
        assertThat(race(request("withdraw", "c", "15"), request("deposit", "d", "5")))
                .containsExactly(201, 201);
        persisted("20", 4);
    }

    @Test
    void databaseRejectsDuplicateAfterFlushAndWaitingWriterSeesRollback() throws Exception {
        try (var pool = Executors.newSingleThreadExecutor()) {
            var gate = new CyclicBarrier(2);
            var writer = pool.submit(() -> {
                gate.await(10, SECONDS);
                return wallet.apply(7, id, DEPOSIT, "retry", BigDecimal.ONE);
            });
            assertThrows(DuplicateKeyException.class, () -> tx.executeWithoutResult(status -> {
                wallet.apply(7, id, DEPOSIT, "retry", BigDecimal.TEN);
                persisted("10", 1);
                try {
                    gate.await(10, SECONDS);
                } catch (Exception ex) {
                    throw new AssertionError(ex);
                }
                // Prove the second writer is blocked by this transaction before provoking rollback.
                await().atMost(5, SECONDS).pollInSameThread().until(() -> jdbc.queryForObject("""
                        SELECT EXISTS (
                            SELECT 1 FROM pg_stat_activity
                            WHERE pg_backend_pid() = ANY(pg_blocking_pids(pid))
                        )
                        """, Boolean.class));
                jdbc.update("""
                        INSERT INTO wallet_transactions
                        (account_id, transaction_type, amount, status, reference_id, balance_after)
                        VALUES (?, 'DEPOSIT', 10, 'COMPLETED', 'retry', 10)
                        """, id);
            }));
            assertThat(writer.get(10, SECONDS).replay()).isFalse();
            persisted("1", 1);
        }
    }
}
