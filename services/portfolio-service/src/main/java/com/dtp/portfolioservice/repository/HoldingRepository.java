package com.dtp.portfolioservice.repository;

import com.dtp.portfolioservice.entity.Holding;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;

import java.util.Optional;

public interface HoldingRepository extends JpaRepository<Holding, Long> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<Holding> findByAccountIdAndInstrumentId(long accountId, long instrumentId);
}
