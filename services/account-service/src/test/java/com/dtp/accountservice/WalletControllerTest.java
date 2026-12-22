package com.dtp.accountservice;

import com.dtp.accountservice.config.SecurityConfig;
import com.dtp.accountservice.controller.WalletController;
import com.dtp.accountservice.security.IdentityUnavailableException;
import com.dtp.accountservice.security.UserIdentityClient;
import com.dtp.accountservice.service.WalletService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(WalletController.class)
@Import(SecurityConfig.class)
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class WalletControllerTest {
    private static final String BASE = "/api/v1/accounts/1/";
    @Autowired MockMvc mvc;
    @MockitoBean UserIdentityClient identities;
    @MockitoBean WalletService wallet;

    @BeforeEach
    void identity() {
        when(identities.verify("valid")).thenReturn(7L);
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", "{}", "{", "{\"amount\":null}", "{\"amount\":0}", "{\"amount\":-1}",
            "{\"amount\":0.00001}", "{\"amount\":1.00000}", "{\"amount\":1000000000000000}",
            "{\"amount\":1e100}", "{\"amount\":\"10\"}", "{\"amount\":1,\"userId\":8}"})
    void invalidAmountsNeverReachWallet(String body) throws Exception {
        for (String op : new String[]{"deposit", "withdraw"}) {
            mvc.perform(post(BASE + op).header("Authorization", "Bearer valid")
                    .header("Idempotency-Key", "key").contentType("application/json").content(body))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.status").value(400));
        }
        verifyNoInteractions(wallet);
    }

    @Test
    void ambiguousRequestsAreRejected() throws Exception {
        for (String body : new String[]{"{\"amount\":1,\"amount\":2}", "{\"amount\":1} {}"}) {
            mvc.perform(post(BASE + "deposit").header("Authorization", "Bearer valid")
                    .header("Idempotency-Key", "key").contentType("application/json").content(body))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(post(BASE + "deposit").header("Authorization", "Bearer valid")
                .header("Idempotency-Key", "key", "second").contentType("application/json").content("{\"amount\":1}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(wallet);
    }

    @Test
    void invalidKeys() throws Exception {
        for (String key : new String[]{null, "", "bad key", "a/b", "x".repeat(101)}) {
            var request = post(BASE + "deposit").header("Authorization", "Bearer valid")
                    .contentType("application/json").content("{\"amount\":1}");
            if (key != null) {
                request.header("Idempotency-Key", key);
            }
            mvc.perform(request).andExpect(status().isBadRequest()).andExpect(jsonPath("$.status").value(400));
        }
        verifyNoInteractions(wallet);
    }

    @ParameterizedTest
    @ValueSource(strings = {"?size=0", "?size=101", "?page=-1", "?page=10001", "?page=bad"})
    void invalidPagination(String query) throws Exception {
        mvc.perform(get(BASE + "transactions" + query).header("Authorization", "Bearer valid"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(wallet);
    }

    @Test
    void authenticationFailsClosed() throws Exception {
        when(identities.verify("invalid")).thenThrow(new BadCredentialsException("private"));
        when(identities.verify("offline")).thenThrow(new IdentityUnavailableException());
        mvc.perform(post(BASE + "deposit")).andExpect(status().isUnauthorized());
        mvc.perform(post(BASE + "withdraw").header("Authorization", "Bearer invalid"))
                .andExpect(status().isUnauthorized()).andExpect(content().string(not(containsString("private"))));
        mvc.perform(get(BASE + "transactions").header("Authorization", "Bearer offline"))
                .andExpect(status().isServiceUnavailable());
        verifyNoInteractions(wallet);
    }

    @Test
    void databaseErrorsAreRedacted() throws Exception {
        when(wallet.history(7, 1, 0, 20)).thenThrow(new IllegalStateException("private SQL"));
        mvc.perform(get(BASE + "transactions").header("Authorization", "Bearer valid"))
                .andExpect(status().isInternalServerError())
                .andExpect(content().string(not(containsString("private SQL"))));
    }
}
