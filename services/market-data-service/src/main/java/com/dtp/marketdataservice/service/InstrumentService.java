package com.dtp.marketdataservice.service;

import com.dtp.marketdataservice.dto.response.InstrumentPage;
import com.dtp.marketdataservice.dto.response.InstrumentResponse;
import com.dtp.marketdataservice.dto.response.MarketQuoteResponse;
import com.dtp.marketdataservice.entity.Instrument;
import com.dtp.marketdataservice.enums.InstrumentStatus;
import com.dtp.marketdataservice.enums.InstrumentType;
import com.dtp.marketdataservice.exception.InstrumentNotFoundException;
import com.dtp.marketdataservice.repository.InstrumentRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Locale;

@Service
@Transactional(readOnly = true)
public class InstrumentService {
    private final InstrumentRepository instruments;

    public InstrumentService(InstrumentRepository instruments) {
        this.instruments = instruments;
    }

    public InstrumentPage list(int page, int size, String search, InstrumentType type, InstrumentStatus status) {
        return InstrumentPage.from(instruments.search(status, type, search.strip(), PageRequest.of(page, size))
                .map(InstrumentResponse::from));
    }

    public InstrumentResponse byId(long id) {
        return instruments.findById(id).map(InstrumentResponse::from)
                .orElseThrow(InstrumentNotFoundException::new);
    }

    public InstrumentResponse bySymbol(String symbol) {
        return InstrumentResponse.from(resolve(symbol));
    }

    public MarketQuoteResponse quote(String symbol) {
        return MarketQuoteResponse.from(resolve(symbol));
    }

    private Instrument resolve(String symbol) {
        var matches = instruments.findTop2BySymbolIgnoreCase(symbol.toUpperCase(Locale.ROOT));
        if (matches.isEmpty()) {
            throw new InstrumentNotFoundException();
        }
        if (matches.size() > 1) {
            throw new IllegalStateException("Ambiguous instrument symbol");
        }
        return matches.getFirst();
    }
}
