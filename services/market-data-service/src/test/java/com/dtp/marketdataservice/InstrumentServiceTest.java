package com.dtp.marketdataservice;

import com.dtp.marketdataservice.entity.Instrument;
import com.dtp.marketdataservice.enums.InstrumentStatus;
import com.dtp.marketdataservice.enums.InstrumentType;
import com.dtp.marketdataservice.exception.InstrumentNotFoundException;
import com.dtp.marketdataservice.repository.InstrumentRepository;
import com.dtp.marketdataservice.service.InstrumentService;
import com.dtp.marketdataservice.service.MarketCache;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class InstrumentServiceTest {
    private static MarketCache disabledCache() {
        var cache = mock(MarketCache.class);
        when(cache.lookup(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any())).thenAnswer(call ->
                call.getArgument(2, java.util.function.Supplier.class).get());
        return cache;
    }
    private final InstrumentRepository repository = mock(InstrumentRepository.class);
    private final InstrumentService service = new InstrumentService(repository, disabledCache());

    @Test
    void normalizesLookupAndPreservesStoredSymbol() {
        var stock = new Instrument("MiXeD", "Demo", InstrumentType.STOCK);
        stock.setCurrentPrice(new BigDecimal("999999999999999.9999"));
        when(repository.findTop2BySymbolIgnoreCase("MIXED")).thenReturn(List.of(stock));
        assertThat(service.bySymbol("mixed").symbol()).isEqualTo("MiXeD");
        assertThat(service.quote("Mixed").price()).isEqualTo(new BigDecimal("999999999999999.9999"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1.0000"})
    void invalidStoredPriceIsNeverAnAvailableQuote(String price) {
        var stock = new Instrument("TEST", "Test", InstrumentType.STOCK);
        stock.setCurrentPrice(new BigDecimal(price));
        when(repository.findTop2BySymbolIgnoreCase("TEST")).thenReturn(List.of(stock));
        var result = service.quote("test");
        assertThat(result.price()).isNull();
        assertThat(result.quoteStatus()).isEqualTo("UNAVAILABLE");
        assertThat(result.instrumentStatus()).isEqualTo(InstrumentStatus.ACTIVE);
    }

    @Test
    void unknownSymbolIsNotAnUnavailableQuote() {
        assertThrows(InstrumentNotFoundException.class, () -> service.quote("UNKNOWN"));
    }
}
