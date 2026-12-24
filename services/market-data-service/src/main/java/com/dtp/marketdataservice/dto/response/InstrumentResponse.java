package com.dtp.marketdataservice.dto.response;

import com.dtp.marketdataservice.entity.Instrument;
import com.dtp.marketdataservice.enums.InstrumentStatus;
import com.dtp.marketdataservice.enums.InstrumentType;

import java.math.BigDecimal;

public record InstrumentResponse(Long id, String symbol, String name, InstrumentType instrumentType,
                                 BigDecimal currentPrice, InstrumentStatus status) {
    public static InstrumentResponse from(Instrument instrument) {
        return new InstrumentResponse(instrument.getId(), instrument.getSymbol(), instrument.getName(),
                instrument.getInstrumentType(), instrument.getCurrentPrice(), instrument.getStatus());
    }
}
