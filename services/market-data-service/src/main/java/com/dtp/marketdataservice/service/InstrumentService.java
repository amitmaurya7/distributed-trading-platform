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

import java.util.Locale;

@Service
public class InstrumentService {
    private final InstrumentRepository instruments;
    private final MarketCache cache;

    public InstrumentService(InstrumentRepository instruments, MarketCache cache) {
        this.instruments = instruments;
        this.cache = cache;
    }

    public InstrumentPage list(int page, int size, String search, InstrumentType type, InstrumentStatus status) {
        return InstrumentPage.from(instruments.search(status, type, search.strip(), PageRequest.of(page, size))
                .map(InstrumentResponse::from));
    }

    public InstrumentResponse byId(long id) {
        return cache.lookup("instrument:id:" + id, InstrumentResponse.class, () -> freshById(id));
    }

    public InstrumentResponse freshById(long id) {
        return instruments.findById(id).map(InstrumentResponse::from)
                .orElseThrow(InstrumentNotFoundException::new);
    }

    public InstrumentResponse bySymbol(String symbol) {
        String key = symbol.toUpperCase(Locale.ROOT);
        return cache.lookup("instrument:symbol:" + key, InstrumentResponse.class,
                () -> InstrumentResponse.from(resolve(key)));
    }

    public MarketQuoteResponse quote(String symbol) {
        String key = symbol.toUpperCase(Locale.ROOT);
        return cache.lookup("quote:symbol:" + key, MarketQuoteResponse.class,
                () -> MarketQuoteResponse.from(resolve(key)));
    }

    private Instrument resolve(String symbol) {
        var matches = instruments.findTop2BySymbolIgnoreCase(symbol);
        if (matches.isEmpty()) {
            throw new InstrumentNotFoundException();
        }
        if (matches.size() > 1) {
            throw new IllegalStateException("Ambiguous instrument symbol");
        }
        return matches.getFirst();
    }
}
