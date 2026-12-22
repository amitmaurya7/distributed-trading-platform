package com.dtp.userservice;

import com.dtp.userservice.entity.User;
import com.dtp.userservice.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.Example;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@Import({PostgresTestConfig.class, JwtTestConfig.class})
@AutoConfigureMockMvc
class UserRegistrationIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired UserRepository users;
    @MockitoSpyBean PasswordEncoder encoder;

    @Test
    void concurrentRegistrationsCommitOnceAndReturnTheSameConflictAsALaterRetry() throws Exception {
        String email = UUID.randomUUID() + "@example.org";
        String password = "x".repeat(254) + "A";
        CyclicBarrier afterDuplicateCheck = new CyclicBarrier(2);
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            afterDuplicateCheck.await(10, TimeUnit.SECONDS);
            return invocation.callRealMethod();
        }).when(encoder).encode(anyString());

        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> register(email, password));
            var second = pool.submit(() -> register("  " + email.toUpperCase(Locale.ROOT) + " ", password));
            var a = first.get(30, TimeUnit.SECONDS);
            var b = second.get(30, TimeUnit.SECONDS);
            boolean firstCreated = a.andReturn().getResponse().getStatus() == 201;
            var created = firstCreated ? a : b;
            var conflict = firstCreated ? b : a;
            created.andExpect(status().isCreated());
            assertDuplicate(conflict);
            assertDuplicate(register(email, password));

            User example = new User();
            example.setStatus(null);
            example.setEmail(email);
            var matches = Example.of(example);
            assertThat(users.count(matches)).isOne();
            User saved = users.findOne(matches).orElseThrow();
            assertThat(saved.getId()).isPositive();
            assertThat(saved.getPassword()).isNotEqualTo(password);
            assertThat(encoder.matches(password, saved.getPassword())).isTrue();
            assertThat(encoder.matches("x".repeat(254) + "B", saved.getPassword())).isFalse();
            assertThat(saved.getPhoneNumber()).isNull();
            created.andExpect(content().json("""
                    {"id":%d,"firstName":"Sam","lastName":null,"email":"%s","status":"ACTIVE"}
                    """.formatted(saved.getId(), email), JsonCompareMode.STRICT));
        }
    }

    private void assertDuplicate(ResultActions result) throws Exception {
        result.andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(content().json("""
                        {"title":"Conflict","status":409,
                         "detail":"Email is already registered.","instance":"/api/v1/users/register"}
                        """, JsonCompareMode.STRICT));
    }

    private ResultActions register(String email, String password) throws Exception {
        return mvc.perform(post("/api/v1/users/register").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"firstName":"Sam","email":"%s","password":"%s"}
                        """.formatted(email, password)));
    }
}
