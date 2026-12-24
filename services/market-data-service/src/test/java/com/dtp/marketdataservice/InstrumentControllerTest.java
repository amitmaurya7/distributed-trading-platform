package com.dtp.marketdataservice;

import com.dtp.marketdataservice.controller.InstrumentController;
import com.dtp.marketdataservice.service.InstrumentService;
import org.hibernate.TransactionException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.InvalidDataAccessResourceUsageException;
import org.springframework.orm.jpa.JpaSystemException;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.sql.SQLException;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(InstrumentController.class)
class InstrumentControllerTest {
    @Autowired MockMvc mvc;
    @MockitoBean InstrumentService service;

    @ParameterizedTest
    @ValueSource(strings = {"?size=0", "?size=-1", "?size=101", "?page=-1", "?page=10001", "?page=abc",
            "?status=DELETED", "?type=BOND", "/0", "/-1", "/abc", "/99999999999999999999999"})
    void rejectsInvalidFiltersAndIds(String suffix) throws Exception {
        mvc.perform(get("/api/v1/instruments" + suffix))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.status").value(400))
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"));
        verifyNoInteractions(service);
    }

    @ParameterizedTest
    @ValueSource(strings = {" ", "BAD VALUE", "ABC!", "_ABC", "1234567890123456789012345678901"})
    void validatesBothSymbolRoutes(String symbol) throws Exception {
        for (String route : new String[]{"/instruments/symbol/", "/market/quotes/"}) {
            mvc.perform(get("/api/v1" + route + "{symbol}", symbol)).andExpect(status().isBadRequest());
        }
        verifyNoInteractions(service);
    }

    @Test
    void rejectsOversizedAndControlCharacterSearch() throws Exception {
        for (String term : new String[]{"a".repeat(151), "bad\nterm"}) {
            mvc.perform(get("/api/v1/instruments").param("search", term)).andExpect(status().isBadRequest());
        }
        verifyNoInteractions(service);
    }

    @Test
    void closedConnectionDuringRollbackDoesNotMaskOutage() throws Exception {
        when(service.byId(4)).thenThrow(new JpaSystemException(
                new TransactionException("rollback failed", new SQLException("Connection is closed"))));
        when(service.byId(5)).thenThrow(new JpaSystemException(
                new TransactionException("rollback failed", new SQLException("other failure"))));
        when(service.byId(6)).thenThrow(new JpaSystemException(new TransactionException("other failure")));
        mvc.perform(get("/api/v1/instruments/4")).andExpect(status().isServiceUnavailable())
                .andExpect(content().string(not(containsString("Connection is closed"))));
        mvc.perform(get("/api/v1/instruments/5")).andExpect(status().isInternalServerError());
        mvc.perform(get("/api/v1/instruments/6")).andExpect(status().isInternalServerError());
    }

    @Test
    void classifiesWrappedConnectionFailuresWithoutMaskingOtherSqlErrors() throws Exception {
        for (String state : new String[]{"08006", "42601", null}) {
            var failure = new JpaSystemException(new RuntimeException(new SQLException("private SQL", state)));
            org.mockito.Mockito.doThrow(failure).when(service).byId(3);
            mvc.perform(get("/api/v1/instruments/3"))
                    .andExpect(status().is("08006".equals(state) ? 503 : 500))
                    .andExpect(content().string(not(containsString("private SQL"))));
        }
    }

    @Test
    void distinguishesDatabaseUnavailabilityFromQueryErrorsWithoutLeakingDetails() throws Exception {
        when(service.byId(1)).thenThrow(new DataAccessResourceFailureException("private SQL"));
        when(service.byId(2)).thenThrow(new InvalidDataAccessResourceUsageException("private SQL"));
        mvc.perform(get("/api/v1/instruments/1")).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value(503))
                .andExpect(content().string(not(containsString("private SQL"))));
        mvc.perform(get("/api/v1/instruments/2")).andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.status").value(500))
                .andExpect(content().string(not(containsString("private SQL"))));
    }
}
