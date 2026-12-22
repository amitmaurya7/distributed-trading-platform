package com.dtp.accountservice;

import com.dtp.accountservice.config.SecurityConfig;
import com.dtp.accountservice.controller.AccountController;
import com.dtp.accountservice.security.UserIdentityClient;
import com.dtp.accountservice.service.AccountService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(AccountController.class)
@Import(SecurityConfig.class)
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class AccountControllerTest {

    private static final String BASE = "/api/v1/accounts";
    @Autowired MockMvc mvc;
    @MockitoBean UserIdentityClient identities;
    @MockitoBean AccountService accounts;

    @Test
    void unauthenticatedCallsCannotReachService() throws Exception {
        mvc.perform(post(BASE)).andExpect(status().isUnauthorized());
        mvc.perform(get(BASE + "/me?userId=1")).andExpect(status().isUnauthorized());
        mvc.perform(get(BASE + "/42").header("Authorization", "Basic ignored"))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(accounts, identities);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{", "{\"accountType\":null}", "{\"accountType\":\"MARGIN\"}",
            "{\"accountType\":\"OTHER\"}", "{\"accountType\":0}", "{\"accountType\":\"cash\"}"})
    void rejectsMissingMalformedAndUnsupportedTypes(String body) throws Exception {
        reject(body);
    }

    @ParameterizedTest
    @ValueSource(strings = {"userId", "ownerId", "id", "availableBalance", "blockedBalance", "accountNumber", "status"})
    void rejectsClientControlledFields(String field) throws Exception {
        reject("{\"accountType\":\"CASH\",\"" + field + "\":\"injected\"}");
    }

    private void reject(String body) throws Exception {
        when(identities.verify("fixture")).thenReturn(42L);
        mvc.perform(post(BASE).header("Authorization", "Bearer fixture")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(content().string(not(containsString("injected"))));
        verifyNoInteractions(accounts);
    }

    @Test
    void internalFailuresDoNotLeakDetails() throws Exception {
        when(identities.verify("fixture")).thenReturn(42L);
        when(accounts.list(42L)).thenThrow(new IllegalStateException("private SQL detail"));
        mvc.perform(get(BASE + "/me").header("Authorization", "Bearer fixture"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.detail").value("Account operation failed."))
                .andExpect(content().string(not(containsString("private SQL detail"))));
    }
}
