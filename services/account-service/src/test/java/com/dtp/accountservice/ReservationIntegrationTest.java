package com.dtp.accountservice;

import com.dtp.accountservice.entity.Account;
import com.dtp.accountservice.enums.AccountType;
import com.dtp.accountservice.repository.AccountRepository;
import com.dtp.accountservice.security.UserIdentityClient;
import com.dtp.accountservice.service.ReservationService;
import com.dtp.accountservice.service.ReservationService.Command;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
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
import java.util.concurrent.Future;

import static com.dtp.accountservice.enums.TransactionType.*;
import static com.dtp.accountservice.service.ReservationService.Action.*;
import static com.dtp.accountservice.service.ReservationService.State.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"spring.flyway.enabled=true",
        "spring.flyway.locations=filesystem:../user-service/src/main/resources/db/migration"})
@Import(PostgresTestConfig.class)
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ExtendWith(OutputCaptureExtension.class)
class ReservationIntegrationTest {
    private static final String SECRET = (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "");
    private static final String LOOKUP = (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "");
    @Autowired ReservationService reservations;
    @Autowired WalletService wallet;
    @Autowired AccountRepository accounts;
    @Autowired JdbcTemplate db;
    @Autowired MockMvc mvc;
    @Autowired TransactionTemplate tx;
    @MockitoBean UserIdentityClient identities;
    private final UUID ref = UUID.randomUUID();
    private long id;
    private Command command;

    @DynamicPropertySource
    static void credential(DynamicPropertyRegistry registry) {
        registry.add("PORTFOLIO_ACCOUNT_TOKEN", () -> LOOKUP);
        registry.add("ORDER_RESERVATION_TOKEN", () -> SECRET);
    }

    @BeforeAll
    static void seed(@Autowired JdbcTemplate db) {
        db.update("insert into users(id,first_name,email,password,status) values (8,'Test','r@example.org','unused','ACTIVE')");
    }

    @BeforeEach
    void setup() {
        Account account = new Account(8L, ref.toString(), AccountType.CASH);
        account.setAvailableBalance(new BigDecimal("1000"));
        id = accounts.saveAndFlush(account).getId();
        command = new Command(8, id, new BigDecimal("800"));
    }

    private ResultActions invoke(String credential, String action, int amount) throws Exception {
        var request = post("/internal/v1/reservations/" + ref + "/" + action)
                .contentType("application/json")
                .content("{\"ownerId\":8,\"accountId\":" + id + ",\"amount\":" + amount + "}");
        if (credential != null) {
            request.header("Authorization", "Bearer " + credential);
        }
        return mvc.perform(request);
    }

    private void balances(String available, String blocked, int entries) {
        Account account = accounts.findById(id).orElseThrow();
        assertThat(account.getAvailableBalance()).isEqualByComparingTo(available);
        assertThat(account.getBlockedBalance()).isEqualByComparingTo(blocked);
        assertThat(db.queryForObject("select count(*) from wallet_transactions where account_id=?", Integer.class, id))
                .isEqualTo(entries);
    }

    @Test
    void onlyDedicatedServiceCredentialCanMutate(CapturedOutput output) throws Exception {
        when(identities.verify("valid-user")).thenReturn(8L);
        invoke(null, "RESERVE", 800).andExpect(status().isUnauthorized());
        invoke("valid-user", "RESERVE", 800).andExpect(status().isUnauthorized());
        invoke("wrong", "RELEASE", 800).andExpect(status().isUnauthorized());
        invoke(SECRET, "RESERVE", -1).andExpect(status().isBadRequest());
        balances("1000", "0", 0);
        invoke(SECRET, "RESERVE", 800).andExpect(status().isOk()).andExpect(jsonPath("$.state").value("HELD"));
        invoke(SECRET, "RESERVE", 801).andExpect(status().isConflict());
        invoke("valid-user", "RELEASE", 800).andExpect(status().isUnauthorized());
        balances("200", "800", 1);
        assertThat(output.getAll()).doesNotContain(SECRET, "valid-user");
    }

    @Test
    void durableLedgerAndReleaseAreIdempotent() {
        assertThat(reservations.apply(ref, CHECK, command).state()).isEqualTo(UNKNOWN);
        wallet.apply(8, id, DEPOSIT, ref.toString(), BigDecimal.ONE);
        for (var action : List.of(RESERVE, RESERVE, RESOLVE, CHECK)) {
            assertThat(reservations.apply(ref, action, command).state()).isEqualTo(HELD);
        }
        balances("201", "800", 2);
        for (Command mismatch : List.of(new Command(9, id, command.amount()), new Command(8, id+1, command.amount()))) {
            assertThatThrownBy(() -> reservations.apply(ref, RELEASE, mismatch)).hasMessageContaining("mismatch");
        }
        db.update("update accounts set status='BLOCKED' where id=?", id);
        for (var action : List.of(RELEASE, RELEASE, RESERVE)) {
            assertThat(reservations.apply(ref, action, command).state()).isEqualTo(RELEASED);
        }
        balances("1001", "0", 3);
        assertThat(db.queryForList("select transaction_type from wallet_transactions where reference_id=? order by id",
                String.class, ref.toString())).containsExactly("DEPOSIT", "ORDER_BLOCK", "ORDER_RELEASE");
    }

    @Test
    void releaseBeforeReserveFencesDelayedDelivery() {
        for (var action : List.of(RESOLVE, RELEASE)) {
            var reference = UUID.randomUUID();
            assertThat(reservations.apply(reference, action, command).state()).isEqualTo(RELEASED);
            assertThat(reservations.apply(reference, RESERVE, command).state()).isEqualTo(RELEASED);
        }
        balances("1000", "0", 0);
    }

    @Test
    void foreignMissingAndBlockedOverflowCannotReserve() {
        for (var c : List.of(new Command(9, id, BigDecimal.ONE), new Command(8, id+999, BigDecimal.ONE))) {
            assertThat(reservations.apply(UUID.randomUUID(), RESERVE, c).state()).isEqualTo(NOT_FOUND);
        }
        db.update("update accounts set blocked_balance=999999999999999.9999 where id=?", id);
        assertThat(reservations.apply(ref, RESERVE, command).state()).isEqualTo(REJECTED);
        balances("1000", "999999999999999.9999", 0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"SUSPENDED", "BLOCKED", "CLOSED", "MARGIN"})
    void rejectsIneligibleWallet(String state) {
        if ("MARGIN".equals(state)) {
            db.update("update accounts set account_type='MARGIN' where id=?", id);
        } else {
            db.update("update accounts set status=? where id=?", state, id);
        }
        assertThat(reservations.apply(ref, RESERVE, command).state()).isEqualTo(REJECTED);
        balances("1000", "0", 0);
    }

    @Test
    void compensationHeadroomSurvivesDeposits() {
        reservations.apply(ref, RESERVE, command);
        assertThatThrownBy(() -> wallet.apply(8, id, DEPOSIT, "large", new BigDecimal("999999999999799.9999")))
                .hasMessageContaining("reserved funds");
        reservations.apply(ref, RELEASE, command);
        balances("1000", "0", 2);
    }

    @Test
    void rollbackAfterFlushRemovesReservationLedgerAndBalanceChanges() {
        tx.executeWithoutResult(s -> {
            reservations.apply(ref, RESERVE, command);
            balances("200", "800", 1);
            s.setRollbackOnly();
        });
        balances("1000", "0", 0);
        assertThat(reservations.apply(ref, CHECK, command).state()).isEqualTo(UNKNOWN);
    }

    private void race(List<Callable<?>> tasks) throws Exception {
        var gate = new CyclicBarrier(tasks.size());
        try (var pool = Executors.newFixedThreadPool(tasks.size())) {
            var futures = tasks.stream().map(task -> pool.submit(() -> {
                gate.await(10, SECONDS);
                return task.call();
            })).toList();
            for (Future<?> future : futures) {
                future.get(15, SECONDS);
            }
        }
    }

    @Test
    void simultaneousOrdersCannotOverspend() throws Exception {
        UUID other = UUID.randomUUID();
        race(List.of(() -> reservations.apply(ref, RESERVE, command), () -> reservations.apply(other, RESERVE, command)));
        assertThat(List.of(reservations.apply(ref, CHECK, command).state(), reservations.apply(other, CHECK, command).state()))
                .containsExactlyInAnyOrder(HELD, REJECTED);
        balances("200", "800", 1);
    }

    @Test
    void concurrentDuplicateWithWalletWriters() throws Exception {
        race(List.of(() -> reservations.apply(ref, RESERVE, command), () -> reservations.apply(ref, RESERVE, command),
                () -> wallet.apply(8, id, DEPOSIT, "credit", BigDecimal.TEN),
                () -> wallet.apply(8, id, WITHDRAWAL, "debit", BigDecimal.ONE)));
        balances("209", "800", 3);
    }

    @Test
    void releaseRequiresRealHoldAndLedger() {
        assertThatThrownBy(() -> reservations.releaseAccepted(ref, command)).hasMessageContaining("No accepted");
        reservations.apply(ref, RESOLVE, command);
        assertThatThrownBy(() -> reservations.releaseAccepted(ref, command)).hasMessageContaining("ledger");
        balances("1000", "0", 0);
    }

    @Test
    void concurrentAcceptedReleaseAfterRestriction() throws Exception {
        reservations.apply(ref, RESERVE, command);
        db.update("update accounts set status='BLOCKED' where id=?", id);
        race(List.of(() -> reservations.releaseAccepted(ref, command), () -> reservations.releaseAccepted(ref, command)));
        assertThat(reservations.releaseAccepted(ref, command).releasedAmount()).isEqualByComparingTo("800");
        balances("1000", "0", 2);
    }

    @Test
    void unsafeReleaseRollsBack() {
        reservations.apply(ref, RESERVE, command);
        db.update("update accounts set blocked_balance=799 where id=?", id);
        assertThatThrownBy(() -> reservations.releaseAccepted(ref, command)).hasMessageContaining("Unsafe");
        db.update("update accounts set blocked_balance=800,available_balance=999999999999999 where id=?", id);
        assertThatThrownBy(() -> reservations.releaseAccepted(ref, command)).hasMessageContaining("Unsafe");
        assertThat(reservations.apply(ref, CHECK, command).state()).isEqualTo(HELD);
        balances("999999999999999", "800", 1);
    }

    private ResultActions acceptedRelease(String token) throws Exception {
        return mvc.perform(post("/internal/v1/reservations/" + ref + "/RELEASE")
                .header("Authorization", "Bearer " + token)
                .header("X-Accepted-Order", "true")
                .contentType("application/json")
                .content("{\"ownerId\":8,\"accountId\":" + id + ",\"amount\":800}"));
    }

    @Test
    void strictReleaseRequiresServiceIdentityAndSurvivesLedgerWriteFailure(CapturedOutput output) throws Exception {
        reservations.apply(ref, RESERVE, command);
        when(identities.verify("valid-user")).thenReturn(8L);
        acceptedRelease("valid-user").andExpect(status().isUnauthorized());
        acceptedRelease("wrong").andExpect(status().isUnauthorized());
        db.execute("alter table wallet_transactions add constraint simulate_release_failure check (account_id<>"
                + id + " or transaction_type<>'ORDER_RELEASE')");
        try {
            acceptedRelease(SECRET).andExpect(status().isInternalServerError())
                    .andExpect(jsonPath("$.detail").value("Account operation failed."));
            balances("200", "800", 1);
            assertThat(reservations.apply(ref, CHECK, command).state()).isEqualTo(HELD);
        } finally {
            db.execute("alter table wallet_transactions drop constraint simulate_release_failure");
        }
        for (int attempt = 0; attempt < 2; attempt++) {
            acceptedRelease(SECRET).andExpect(status().isOk())
                    .andExpect(jsonPath("$.reference").value(ref.toString()))
                    .andExpect(jsonPath("$.state").value("RELEASED"))
                    .andExpect(jsonPath("$.releasedAmount").value(800));
        }
        balances("1000", "0", 2);
        assertThat(output.getAll()).doesNotContain(SECRET, "valid-user");
    }

    private ResultActions eligibility(String token, long owner) throws Exception {
        return mvc.perform(post("/internal/v1/account-eligibility").header("Authorization", "Bearer " + token)
                .contentType("application/json").content("{\"ownerId\":" + owner + ",\"accountId\":" + id + "}"));
    }

    @Test
    void eligibilityIsOwnerScopedAndCannotMutateWallet() throws Exception {
        eligibility(SECRET, 8).andExpect(status().isForbidden());
        eligibility("user", 8).andExpect(status().isUnauthorized());
        invoke(LOOKUP, "RESERVE", 800).andExpect(status().isForbidden());
        eligibility(LOOKUP, 7).andExpect(jsonPath("$.eligibility").value("NOT_FOUND"));
        eligibility(LOOKUP, 8).andExpect(jsonPath("$.eligibility").value("ELIGIBLE"))
                .andExpect(jsonPath("$.availableBalance").doesNotExist());
        db.update("update accounts set account_type='MARGIN' where id=?", id);
        eligibility(LOOKUP, 8).andExpect(jsonPath("$.eligibility").value("REJECTED"));
        db.update("update accounts set status='BLOCKED',account_type='CASH' where id=?", id);
        eligibility(LOOKUP, 8).andExpect(jsonPath("$.eligibility").value("REJECTED"));
        balances("1000", "0", 0);
    }
}
