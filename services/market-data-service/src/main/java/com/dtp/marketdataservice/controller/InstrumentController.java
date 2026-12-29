package com.dtp.marketdataservice.controller;

import com.dtp.marketdataservice.dto.response.InstrumentPage;
import com.dtp.marketdataservice.dto.response.InstrumentResponse;
import com.dtp.marketdataservice.dto.response.MarketQuoteResponse;
import com.dtp.marketdataservice.enums.InstrumentStatus;
import com.dtp.marketdataservice.enums.InstrumentType;
import com.dtp.marketdataservice.service.InstrumentService;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class InstrumentController {
    private static final String SYMBOL = "[a-zA-Z0-9][a-zA-Z0-9.&_-]{0,29}";
    private final InstrumentService instruments;

    public InstrumentController(InstrumentService instruments) {
        this.instruments = instruments;
    }

    @GetMapping("/instruments")
    public InstrumentPage list(@RequestParam(defaultValue = "0") @Min(0) @Max(10000) int page,
                               @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size,
                               @RequestParam(defaultValue = "") @Pattern(regexp = "[^\\p{Cntrl}]{0,150}") String search,
                               @RequestParam(required = false) InstrumentType type,
                               @RequestParam(defaultValue = "ACTIVE") InstrumentStatus status) {
        return instruments.list(page, size, search, type, status);
    }

    @GetMapping("/instruments/{id}")
    public InstrumentResponse byId(@PathVariable @Positive long id,
                                   @RequestHeader(value = "Cache-Control", defaultValue = "") String control) {
        return "no-cache".equalsIgnoreCase(control) ? instruments.freshById(id) : instruments.byId(id);
    }

    @GetMapping("/instruments/symbol/{symbol}")
    public InstrumentResponse bySymbol(@PathVariable @Pattern(regexp = SYMBOL) String symbol) {
        return instruments.bySymbol(symbol);
    }

    @GetMapping("/market/quotes/{symbol}")
    public MarketQuoteResponse quote(@PathVariable @Pattern(regexp = SYMBOL) String symbol) {
        return instruments.quote(symbol);
    }
}
