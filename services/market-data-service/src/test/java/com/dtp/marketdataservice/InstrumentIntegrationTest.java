package com.dtp.marketdataservice;

import com.dtp.marketdataservice.entity.Instrument;
import com.dtp.marketdataservice.enums.InstrumentStatus;
import com.dtp.marketdataservice.repository.InstrumentRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.jdbc.Sql;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@Import(PostgresTestConfig.class)
@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.flyway.locations=filesystem:../user-service/src/main/resources/db/migration"
})
@AutoConfigureMockMvc
@Transactional
@Sql("/simulated-instruments.sql")
class InstrumentIntegrationTest {
    private static final String BASE = "/api/v1/instruments";
    private static final String QUOTES = "/api/v1/market/quotes/";
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired InstrumentRepository repository;

    @Test
    @Sql(statements = "SELECT 1")
    void freshDatabaseHasNoAutomaticSeed() throws Exception {
        mvc.perform(get(BASE)).andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(0))
                .andExpect(jsonPath("$.totalPages").value(0)).andExpect(jsonPath("$.content").isEmpty());
        assertThat(jdbc.queryForObject("select count(*) from instruments", Long.class)).isZero();
    }

    @Test
    void publicCatalogDefaultsToActiveOnly() throws Exception {
        mvc.perform(get(BASE)).andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(0)).andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.totalElements").value(4)).andExpect(jsonPath("$.totalPages").value(1))
                .andExpect(jsonPath("$.content[*].symbol").value(
                        org.hamcrest.Matchers.contains("DEMO-ETF", "INFY", "RELIANCE", "TCS")))
                .andExpect(jsonPath("$.content[*].version").doesNotExist());
    }

    @Test
    void pagesAreBoundedAndStable() throws Exception {
        for (int page = 0; page < 2; page++) {
            mvc.perform(get(BASE).param("size", "2").param("page", String.valueOf(page)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.totalPages").value(2))
                    .andExpect(jsonPath("$.totalElements").value(4)).andExpect(jsonPath("$.content.length()").value(2))
                    .andExpect(jsonPath("$.content[0].symbol").value(page == 0 ? "DEMO-ETF" : "RELIANCE"));
        }
        mvc.perform(get(BASE + "?page=2&size=2")).andExpect(jsonPath("$.content").isEmpty())
                .andExpect(jsonPath("$.totalElements").value(4));
    }

    @ParameterizedTest
    @CsvSource({"search=tcs,TCS", "search=LiAn,RELIANCE", "search=nsULt,TCS", "type=ETF,DEMO-ETF",
            "status=INACTIVE,ICICIBANK", "status=SUSPENDED,HDFCBANK",
            "type=STOCK&search=bank&status=SUSPENDED,HDFCBANK", "type=ETF&search=BANK,DEMO-ETF"})
    void combinesFilters(String query, String expected) throws Exception {
        mvc.perform(get(BASE + "?" + query)).andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].symbol").value(expected));
    }

    @Test
    void repositoryUsesLiteralSubstringsAndHonorsStatus() {
        for (String term : new String[]{"%", "_", "ICICI", "missing"}) {
            assertThat(repository.search(InstrumentStatus.ACTIVE, null, term, PageRequest.of(0, 20)))
                    .isEmpty();
        }
        assertThat(repository.findTop2BySymbolIgnoreCase("rel")).isEmpty();
        assertThat(repository.findTop2BySymbolIgnoreCase("reliance")).extracting(Instrument::getSymbol)
                .containsExactly("RELIANCE");
    }

    @Test
    void supportsTrimmedSearchStockAndNoMatches() throws Exception {
        mvc.perform(get(BASE + "?type=STOCK")).andExpect(jsonPath("$.totalElements").value(3));
        mvc.perform(get(BASE).param("search", "  InfO  ")).andExpect(jsonPath("$.content[0].symbol").value("INFY"));
        mvc.perform(get(BASE + "?search=absent")).andExpect(status().isOk())
                .andExpect(jsonPath("$.content").isEmpty()).andExpect(jsonPath("$.totalElements").value(0));
    }

    @Test
    void lookupByIdAndLowercaseSymbolReturnsPublicFieldsEvenForSuspendedStock() throws Exception {
        Long id = jdbc.queryForObject("select id from instruments where symbol='HDFCBANK'", Long.class);
        String detail = mvc.perform(get(BASE + "/" + id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(id)).andExpect(jsonPath("$.symbol").value("HDFCBANK"))
                .andExpect(jsonPath("$.status").value("SUSPENDED"))
                .andExpect(jsonPath("$.name").value("HDFC Bank")).andExpect(jsonPath("$.instrumentType").value("STOCK"))
                .andExpect(jsonPath("$.version").doesNotExist()).andExpect(jsonPath("$.updatedAt").doesNotExist())
                .andReturn().getResponse().getContentAsString();
        mvc.perform(get(BASE + "/symbol/hdfcbank")).andExpect(status().isOk()).andExpect(content().string(detail));
    }

    @Test
    void unknownAndPartialExactLookupsReturnProblemDetails() throws Exception {
        for (String path : new String[]{BASE + "/999999", BASE + "/symbol/REL", QUOTES + "UNKNOWN"}) {
            mvc.perform(get(path)).andExpect(status().isNotFound()).andExpect(jsonPath("$.status").value(404))
                    .andExpect(jsonPath("$.detail").value("Instrument not found."));
        }
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @Sql(statements = """
            insert into instruments(symbol,name,instrument_type,status,current_price)
            values ('QUOTE-TEST','Quote test','STOCK','ACTIVE',1450.1234);
            """)
    @Sql(statements = "delete from instruments where symbol='QUOTE-TEST'", executionPhase = Sql.ExecutionPhase.AFTER_TEST_METHOD)
    void quoteIsStoredDecimalWithoutMarketTimestampOrLiveClaim() throws Exception {
        mvc.perform(get(QUOTES + "quote-test")).andExpect(status().isOk())
                .andExpect(content().string(containsString("\"price\":1450.1234")))
                .andExpect(jsonPath("$.symbol").value("QUOTE-TEST"))
                .andExpect(jsonPath("$.quoteStatus").value("AVAILABLE"))
                .andExpect(jsonPath("$.priceSource").value("SIMULATED"))
                .andExpect(jsonPath("$.instrumentStatus").value("ACTIVE"))
                .andExpect(jsonPath("$.lastUpdated").doesNotExist())
                .andExpect(content().string(not(containsString("LIVE"))));
        jdbc.update("update instruments set current_price=999999999999999.9999 where symbol='QUOTE-TEST'");
        mvc.perform(get(QUOTES + "QUOTE-TEST")).andExpect(content().string(containsString("999999999999999.9999")));
    }

    @ParameterizedTest
    @CsvSource({"INFY,ACTIVE", "HDFCBANK,SUSPENDED", "ICICIBANK,INACTIVE"})
    void unavailableQuoteDoesNotInventPrice(String symbol, String status) throws Exception {
        mvc.perform(get(QUOTES + symbol)).andExpect(status().isOk())
                .andExpect(jsonPath("$.quoteStatus").value("UNAVAILABLE"))
                .andExpect(jsonPath("$.instrumentStatus").value(status))
                .andExpect(jsonPath("$.price").value(nullValue()))
                .andExpect(jsonPath("$.priceSource").value("SIMULATED"));
    }

    @Test
    @Sql({"/simulated-instruments.sql", "/simulated-instruments.sql"})
    void repeatableFixturePreservesUniqueConstraint() {
        assertThat(jdbc.queryForObject("select count(*) from instruments", Long.class)).isEqualTo(6);
        assertThrows(DuplicateKeyException.class, () -> jdbc.update("""
                insert into instruments(symbol,name,instrument_type,status) values ('TCS','Duplicate','STOCK','ACTIVE')
                """));
    }

    @Test
    void caseVariantsNeverReturnAnArbitraryQuote() throws Exception {
        jdbc.update("insert into instruments(symbol,name,instrument_type,status) values ('tcs','Variant','STOCK','ACTIVE')");
        mvc.perform(get(QUOTES + "Tcs")).andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.detail").value("Instrument request failed."));
    }

    @Test
    void onlyReadRoutesAndHealthAreExposed() throws Exception {
        mvc.perform(post(BASE)).andExpect(status().isMethodNotAllowed());
        mvc.perform(put(QUOTES + "TCS")).andExpect(status().isMethodNotAllowed());
        mvc.perform(delete(BASE + "/1")).andExpect(status().isMethodNotAllowed());
        mvc.perform(get("/actuator/health")).andExpect(status().isOk()).andExpect(jsonPath("$.components").doesNotExist());
        mvc.perform(get("/actuator")).andExpect(status().isNotFound());
        mvc.perform(get("/actuator/info")).andExpect(status().isNotFound());
        mvc.perform(get("/actuator/env")).andExpect(status().isNotFound());
    }
}
