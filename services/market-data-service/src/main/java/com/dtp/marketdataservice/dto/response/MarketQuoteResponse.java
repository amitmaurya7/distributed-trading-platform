package com.dtp.marketdataservice.dto.response;

import com.dtp.marketdataservice.entity.Instrument;
import com.dtp.marketdataservice.enums.InstrumentStatus;

import java.math.BigDecimal;

public record MarketQuoteResponse(String symbol, BigDecimal price, String quoteStatus,
                                  String priceSource, InstrumentStatus instrumentStatus) {
    public static MarketQuoteResponse from(Instrument instrument) {
        BigDecimal price = instrument.getCurrentPrice();
        boolean available = instrument.getStatus() == InstrumentStatus.ACTIVE
                && price != null && price.signum() > 0;
        return new MarketQuoteResponse(instrument.getSymbol(), available ? price : null,
                available ? "AVAILABLE" : "UNAVAILABLE", "SIMULATED", instrument.getStatus());
    }
}
