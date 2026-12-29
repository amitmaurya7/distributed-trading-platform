package com.dtp.marketdataservice.repository;

import com.dtp.marketdataservice.entity.Instrument;
import com.dtp.marketdataservice.enums.InstrumentStatus;
import com.dtp.marketdataservice.enums.InstrumentType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

@Transactional(readOnly = true)
public interface InstrumentRepository extends Repository<Instrument, Long> {
    Optional<Instrument> findById(long id);

    // V1 permits case variants. Fetch enough to detect ambiguity without loading all matches.
    List<Instrument> findTop2BySymbolIgnoreCase(String symbol);

    @Query("""
            select i from Instrument i
            where i.status = :status and (:type is null or i.instrumentType = :type)
              and (:term = '' or locate(upper(:term), upper(i.symbol)) > 0
                              or locate(upper(:term), upper(i.name)) > 0)
            order by upper(i.symbol), i.id
            """)
    Page<Instrument> search(InstrumentStatus status, InstrumentType type, String term, Pageable pageable);
}
