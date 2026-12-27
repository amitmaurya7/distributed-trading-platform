package com.dtp.portfolioservice;

import com.dtp.portfolioservice.client.AccountEligibility;
import com.dtp.portfolioservice.service.ShareReservations;
import com.dtp.portfolioservice.service.ShareReservations.*;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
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
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;

import static com.dtp.portfolioservice.service.ShareReservations.Action.*;
import static com.dtp.portfolioservice.service.ShareReservations.Eligibility.ELIGIBLE;
import static com.dtp.portfolioservice.service.ShareReservations.State.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"spring.flyway.enabled=true",
        "spring.flyway.locations=filesystem:../user-service/src/main/resources/db/migration"})
@Import(PostgresTestConfig.class)
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ExtendWith(OutputCaptureExtension.class)
class PortfolioServiceApplicationTests {
    private static final String TOKEN = (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "");
    @Autowired JdbcTemplate db;
    @Autowired MockMvc mvc;
    @Autowired ShareReservations inventory;
    @Autowired TransactionTemplate tx;
    @MockitoBean AccountEligibility accounts;
    private final UUID ref = UUID.randomUUID();
    private final Command command = new Command(7, 1, 2, new BigDecimal("6"));

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) {
        registry.add("ORDER_SHARE_TOKEN", () -> TOKEN);
    }

    @BeforeAll
    static void seed(@Autowired JdbcTemplate db) {
        db.update("insert into users(id,first_name,email,password,status) values(7,'Test','s@example.org','unused','ACTIVE')");
        db.update("insert into accounts(id,user_id,account_number,account_type,status) values(1,7,'a','CASH','ACTIVE')");
        db.update("insert into instruments(id,symbol,name,instrument_type,status) values(2,'T','Test','STOCK','ACTIVE')");
        db.update("insert into holdings(account_id,instrument_id,quantity,average_price) values(1,2,10,45.67)");
    }

    @BeforeEach
    void setup() {
        db.update("delete from share_reservations");
        db.update("update holdings set quantity=10,blocked_quantity=0");
        when(accounts.verify(7, 1)).thenReturn(ELIGIBLE);
    }

    private void balance(int blocked) {
        assertThat(db.queryForObject("""
                select quantity=10 and average_price=45.67 and blocked_quantity=?
                and quantity-blocked_quantity=? from holdings where account_id=1 and instrument_id=2
                """, Boolean.class, blocked, 10-blocked)).isTrue();
    }

    private ResultActions send(String token, String action, String quantity) throws Exception {
        var request = post("/internal/v1/share-reservations/" + ref + "/" + action)
                .contentType("application/json")
                .content("{\"ownerId\":7,\"accountId\":1,\"instrumentId\":2,\"quantity\":" + quantity + "}");
        if (token != null) request.header("Authorization", "Bearer " + token);
        return mvc.perform(request);
    }

    @Test
    void authenticatedReplayAndFencing(CapturedOutput logs) throws Exception {
        send(null, "RESERVE", "4").andExpect(status().isUnauthorized());
        send("user.jwt.value", "RESERVE", "4").andExpect(status().isUnauthorized());
        send("wrong", "RELEASE", "4").andExpect(status().isUnauthorized());
        for (String invalid : new String[]{"0","-1","1.00001","1000000000000000","\"2\""}) {
            send(TOKEN, "RESERVE", invalid).andExpect(status().isBadRequest());
        }
        verifyNoInteractions(accounts);
        send(TOKEN, "CHECK", "4").andExpect(jsonPath("$.state").value("UNKNOWN"));
        send(TOKEN, "RESERVE", "4").andExpect(jsonPath("$.state").value("HELD"));
        send(TOKEN, "RESERVE", "4.0000").andExpect(jsonPath("$.state").value("HELD"));
        send(TOKEN, "RESERVE", "5").andExpect(status().isConflict());
        balance(4);
        for (String action : new String[]{"RELEASE","RELEASE","RESERVE"}) {
            send(TOKEN, action, "4").andExpect(jsonPath("$.state").value("RELEASED"));
        }
        verify(accounts).verify(7, 1);
        balance(0);
        assertThat(logs.getAll()).doesNotContain(TOKEN, "user.jwt.value");
    }

    @Test
    void eligibilityFailureNeverAuthorizes() throws Exception {
        when(accounts.verify(7, 1)).thenThrow(new IllegalStateException("private")).thenReturn(Eligibility.NOT_FOUND);
        send(TOKEN, "RESERVE", "4").andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.detail").value("Share reservation unconfirmed."));
        send(TOKEN, "RESERVE", "4").andExpect(jsonPath("$.state").value("NOT_FOUND"));
        send(TOKEN, "RESERVE", "4").andExpect(jsonPath("$.state").value("NOT_FOUND"));
        balance(0);
    }

    @Test
    void referenceBindsAllParametersAndDenialsAreDurable() {
        assertThat(inventory.apply(ref, RESERVE, command, Eligibility.REJECTED).state()).isEqualTo(REJECTED);
        assertThat(inventory.apply(ref, RESERVE, command, ELIGIBLE).state()).isEqualTo(REJECTED);
        for (Command other : new Command[]{new Command(8,1,2,BigDecimal.TEN),new Command(7,2,2,BigDecimal.ONE),
                new Command(7,1,3,BigDecimal.ONE)}) {
            assertThatThrownBy(() -> inventory.apply(ref, RELEASE, other, null)).isInstanceOf(ReferenceConflict.class);
            assertThat(inventory.apply(UUID.randomUUID(), RESERVE, other, Eligibility.NOT_FOUND).state()).isEqualTo(NOT_FOUND);
        }
        assertThat(inventory.apply(UUID.randomUUID(), RESERVE, new Command(7,2,2,BigDecimal.ONE), ELIGIBLE)
                .state()).isEqualTo(NOT_FOUND);
        balance(0);
    }

    @Test
    void rollbackAndLateDelivery() {
        tx.executeWithoutResult(status -> {
            inventory.apply(ref, RESERVE, command, ELIGIBLE);
            status.setRollbackOnly();
        });
        assertThat(inventory.apply(ref, CHECK, command, null).state()).isEqualTo(UNKNOWN);
        for (Action action : new Action[]{RESOLVE, RELEASE}) {
            UUID key = UUID.randomUUID();
            assertThat(inventory.apply(key, action, command, null).state()).isEqualTo(RELEASED);
            assertThat(inventory.apply(key, RESERVE, command, ELIGIBLE).state()).isEqualTo(RELEASED);
        }
        balance(0);
    }

    @Test
    void concurrentOrdersCannotOversell() throws Exception {
        var gate = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> { gate.await(5, SECONDS); return inventory.apply(ref, RESERVE, command, ELIGIBLE); });
            var second = pool.submit(() -> { gate.await(5, SECONDS); return inventory.apply(UUID.randomUUID(), RESERVE, command, ELIGIBLE); });
            assertThat(java.util.List.of(first.get(10, SECONDS).state(), second.get(10, SECONDS).state()))
                    .containsExactlyInAnyOrder(HELD, REJECTED);
        }
        balance(6);
        assertThatThrownBy(() -> db.update("update holdings set quantity=5"))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        balance(6);
    }

    @Test
    void simultaneousSameReferenceAndHoldingsWriter() throws Exception {
        var gate = new CyclicBarrier(3);
        try (var pool = Executors.newFixedThreadPool(3)) {
            java.util.concurrent.Callable<Receipt> reserve = () -> {
                gate.await(5, SECONDS);
                return inventory.apply(ref, RESERVE, command, ELIGIBLE);
            };
            var first = pool.submit(reserve);
            var second = pool.submit(reserve);
            var writer = pool.submit(() -> {
                gate.await(5, SECONDS);
                return db.update("update holdings set quantity=quantity+1, version=version+1 where account_id=1");
            });
            assertThat(first.get(10, SECONDS).state()).isEqualTo(HELD);
            assertThat(second.get(10, SECONDS).state()).isEqualTo(HELD);
            assertThat(writer.get(10, SECONDS)).isOne();
        }
        assertThat(db.queryForObject("select quantity=11 and blocked_quantity=6 from holdings", Boolean.class)).isTrue();
        assertThat(db.queryForObject("select count(*) from share_reservations", Integer.class)).isOne();
    }

    private ResultActions cancel(String token, long id) throws Exception {
        return mvc.perform(post("/internal/v1/share-reservations/" + ref + "/CANCEL")
                .header("Authorization", "Bearer " + token).contentType("application/json")
                .content("{\"orderId\":" + id + ",\"command\":{\"ownerId\":7,\"accountId\":1,"
                        + "\"instrumentId\":2,\"quantity\":6}}"));
    }

    @Test
    void onlyServiceCanReleaseAndReplayExactOrder(CapturedOutput logs) throws Exception {
        inventory.apply(ref, RESERVE, command, ELIGIBLE);
        cancel("user.jwt.value", 11).andExpect(status().isUnauthorized());
        cancel("wrong", 11).andExpect(status().isUnauthorized());
        cancel(TOKEN, 0).andExpect(status().isBadRequest());
        balance(6);
        for (int i = 0; i < 2; i++) {
            cancel(TOKEN, 11).andExpect(status().isOk()).andExpect(jsonPath("$.state").value("RELEASED"))
                    .andExpect(jsonPath("$.reference").value(ref.toString()))
                    .andExpect(jsonPath("$.command.quantity").value(6))
                    .andExpect(jsonPath("$.cancelledOrderId").value(11));
            balance(0);
        }
        cancel(TOKEN, 12).andExpect(status().isConflict());
        assertThat(inventory.apply(ref, RESERVE, command, ELIGIBLE).state()).isEqualTo(RELEASED);
        verifyNoInteractions(accounts);
        assertThat(logs.getAll()).doesNotContain(TOKEN, "user.jwt.value");
    }

    @Test
    void absentFenceDenialAndCompensationCannotConfirmCancellation() throws Exception {
        cancel(TOKEN, 11).andExpect(status().isConflict());
        assertThat(inventory.apply(ref, CHECK, command, null).state()).isEqualTo(UNKNOWN);
        inventory.apply(ref, RESOLVE, command, null);
        cancel(TOKEN, 11).andExpect(status().isConflict());
        for (Eligibility decision : Eligibility.values()) {
            UUID key = UUID.randomUUID();
            inventory.apply(key, RESERVE, command, decision);
            inventory.apply(key, RELEASE, command, null);
            assertThatThrownBy(() -> inventory.cancel(key, new Cancellation(11, command)))
                    .isInstanceOf(ReferenceConflict.class);
        }
        balance(0);
        assertThat(db.queryForObject("select count(cancelled_order_id) from share_reservations", Integer.class)).isZero();
    }

    @Test
    void strictIdentityAndAggregateMismatchProtectOtherHolds() throws Exception {
        inventory.apply(ref, RESERVE, command, ELIGIBLE);
        BigDecimal six = command.quantity();
        for (Command wrong : new Command[]{new Command(8,1,2,six), new Command(7,3,2,six),
                new Command(7,1,3,six), new Command(7,1,2,BigDecimal.ONE)}) {
            assertThatThrownBy(() -> inventory.cancel(ref, new Cancellation(11, wrong)))
                    .isInstanceOf(ReferenceConflict.class);
        }
        balance(6);
        db.update("update holdings set blocked_quantity=5");
        cancel(TOKEN, 11).andExpect(status().isConflict());
        balance(5);
        assertThat(inventory.apply(ref, CHECK, command, null).state()).isEqualTo(HELD);
    }

    @Test
    void proofAndInventoryRollBackTogether() throws Exception {
        inventory.apply(ref, RESERVE, command, ELIGIBLE);
        tx.executeWithoutResult(status -> {
            inventory.cancel(ref, new Cancellation(11, command));
            status.setRollbackOnly();
        });
        balance(6);
        assertThat(inventory.apply(ref, CHECK, command, null).state()).isEqualTo(HELD);
        db.execute("alter table holdings add constraint fail_inventory_write check(blocked_quantity>0)");
        try {
            cancel(TOKEN, 11).andExpect(status().isServiceUnavailable());
            balance(6);
            assertThat(db.queryForObject("select state='HELD' and cancelled_order_id is null from share_reservations",
                    Boolean.class)).isTrue();
        } finally {
            db.execute("alter table holdings drop constraint fail_inventory_write");
        }
        cancel(TOKEN, 11).andExpect(status().isOk());
        balance(0);
    }

    @Test
    void concurrentCancellationDoesNotReleaseReplacementInventory() throws Exception {
        var other = new Command(7, 1, 2, new BigDecimal("4"));
        inventory.apply(ref, RESERVE, command, ELIGIBLE);
        inventory.apply(UUID.randomUUID(), RESERVE, other, ELIGIBLE);
        var gate = new CyclicBarrier(3);
        var replacement = UUID.randomUUID();
        try (var pool = Executors.newFixedThreadPool(3)) {
            java.util.concurrent.Callable<ReleaseProof> task = () -> {
                gate.await(5, SECONDS);
                return inventory.cancel(ref, new Cancellation(11, command));
            };
            var first = pool.submit(task);
            var second = pool.submit(task);
            var writer = pool.submit(() -> {
                gate.await(5, SECONDS);
                return inventory.apply(replacement, RESERVE, command, ELIGIBLE);
            });
            assertThat(first.get(10, SECONDS)).isEqualTo(second.get(10, SECONDS));
            var outcome = writer.get(10, SECONDS).state();
            assertThat(outcome).isIn(HELD, REJECTED);
            if (outcome == REJECTED) {
                inventory.apply(UUID.randomUUID(), RESERVE, command, ELIGIBLE);
            }
        }
        inventory.cancel(ref, new Cancellation(11, command));
        balance(10);
        assertThat(db.queryForObject("select count(*) from share_reservations where state='HELD'", Integer.class))
                .isEqualTo(2);
    }
}
