package com.dtp.marketdataservice.dto.response;

import org.springframework.data.domain.Page;

import java.util.List;

public record InstrumentPage(List<InstrumentResponse> content, int page, int size, long totalElements, int totalPages) {
    public static InstrumentPage from(Page<InstrumentResponse> result) {
        return new InstrumentPage(result.getContent(), result.getNumber(), result.getSize(),
                result.getTotalElements(), result.getTotalPages());
    }
}
